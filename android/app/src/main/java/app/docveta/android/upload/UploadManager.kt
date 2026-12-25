package app.docveta.android.upload

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.docveta.android.DocvetaApp
import app.docveta.android.data.ApiCall
import app.docveta.android.data.ApiClient
import app.docveta.android.data.ApiException
import app.docveta.android.data.AppJson
import app.docveta.android.data.BulkResult
import app.docveta.android.data.Document
import app.docveta.android.data.Items
import app.docveta.android.data.LOCAL
import app.docveta.android.data.LocalDoc
import app.docveta.android.data.Note
import app.docveta.android.data.PhoneSide
import app.docveta.android.data.Ref
import app.docveta.android.data.SendTo
import app.docveta.android.data.SessionStore
import app.docveta.android.data.Space
import app.docveta.android.data.writeSafely
import app.docveta.android.scan.LocalFiles
import app.docveta.android.scan.PhoneOcr
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class UploadItem(
    val id: String,
    /** Only for items queued by versions before 0.20: the file is in the upload folder, not in the library. */
    val path: String = "",
    val name: String,
    val mime: String,
    val size: Long,
    val spaceId: String? = null,
    val title: String? = null,
    val source: String = "web",
    val status: String = "queued", // queued | uploading | done | duplicate | error
    val progress: Float = 0f,
    val tusUrl: String? = null,
    val docId: String? = null,
    val error: String? = null,
    val duplicateOfId: String? = null,
    val duplicateTitle: String? = null,
    val duplicateInTrash: Boolean = false,
    val allowDuplicate: Boolean = false,
    /** Read by the old versions; now kept with the document. */
    val ocr: String? = null,
    val ocrDir: String? = null,
    val ocrScript: String = "en",
    val queuedAt: Long = 0,
) {
    val active get() = status == "queued" || status == "uploading"
    val localId get() = LOCAL + id
}

/**
 * Adds documents to the phone's [app.docveta.android.data.Library] and sends them to the server.
 *
 * Everything added goes into the library first: it can be opened, searched and edited there right
 * away, with or without a server. This queue only tracks the sending. If it were lost, it would be
 * made again from the library ([schedule]); a document leaves the phone only once the server
 * has confirmed its file, details and notes ([finish]).
 */
class UploadManager(private val context: Context, private val api: ApiClient, private val session: SessionStore, private val phone: PhoneSide) {
    private val library = phone.library
    private val dir = File(context.filesDir, "uploads").apply { mkdirs() }
    private val stateFile = File(dir, "queue.json")
    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<UploadItem>> = _items.asStateFlow()

    init {
        phone.onDeleted = { id -> forget(id.removePrefix(LOCAL)) }
        phone.onWork = { schedule() }
        adoptOldQueue()
    }

    private fun load(): List<UploadItem> = runCatching {
        AppJson.decodeFromString(ListSerializer(UploadItem.serializer()), stateFile.readText())
            .map { if (it.status == "uploading") it.copy(status = "queued") else it } // interrupted: try again
    }.getOrDefault(emptyList())

    /** Files queued by versions before 0.20 lived only in the queue: they move into the library. */
    private fun adoptOldQueue() {
        for (old in _items.value.filter { it.path.isNotEmpty() && it.status != "done" }) {
            val f = File(old.path)
            if (f.isFile && library.get(old.localId) == null) {
                val added = runCatching {
                    library.add(old.name, old.mime, old.title, null, old.source, sendTo(old.spaceId), id = old.localId) { dest, _ -> move(f, dest) }
                }.isSuccess
                if (!added) continue // still where it was; tried again at the next start
                old.ocrDir?.let { File(it).deleteRecursively() }
            }
            _items.update { l -> l.map { if (it.id == old.id) it.copy(path = "", ocr = null, ocrDir = null) else it } }
        }
        save()
        // Files that were in the folder but in no readable queue: nobody knew about them.
        val known = _items.value.map { it.path }.toSet()
        dir.listFiles { f -> f.isFile && f.name.matches(Regex("[0-9a-f-]{36}-.+")) && f.path !in known && f.length() > 0 }?.forEach { f ->
            val name = f.name.drop(37)
            runCatching { library.add(name, app.docveta.android.data.Library.mimeOf(name), null, null, "web", null, id = LOCAL + f.name.take(36)) { dest, _ -> move(f, dest) } }
        }
    }

    private fun move(from: File, to: File) {
        if (from.renameTo(to)) return
        from.copyTo(to, overwrite = true)
        from.delete()
    }

    /** One writer at a time: reading text and uploading change the queue from two workers. */
    @Synchronized
    private fun save() {
        runCatching { writeSafely(stateFile, AppJson.encodeToString(ListSerializer(UploadItem.serializer()), _items.value)) }
    }

    private fun change(id: String, f: (UploadItem) -> UploadItem) {
        _items.update { l -> l.map { if (it.id == id) f(it) else it } }
        save()
    }

    private fun forget(id: String) {
        _items.update { l -> l.filterNot { it.id == id } }
        save()
    }

    /** Where to send something added to [spaceId]; null keeps it on this phone. */
    private fun sendTo(spaceId: String?): SendTo? {
        val account = session.account ?: return null
        if (session.localOnly || spaceId?.startsWith(LOCAL) == true) return null
        val space = spaceOf(spaceId) ?: return null
        return SendTo(account, space.id, space.label)
    }

    private fun spaceOf(id: String?): Space? {
        val spaces = app.docveta.android.data.Repository.meOf(session)?.spaces.orEmpty()
        return spaces.firstOrNull { it.id == id } ?: if (id == null) spaces.firstOrNull { it.isPersonal } ?: spaces.firstOrNull { it.canWrite } else null
    }

    private fun refOf(to: SendTo?): Ref? = to?.let { t -> spaceOf(t.spaceId)?.let { Ref(it.id, it.name, it.color) } ?: Ref(t.spaceId, t.spaceName) }

    /** Copies content from a picker or share sheet into the library. */
    suspend fun enqueue(uri: Uri, spaceId: String?, source: String, title: String? = null): LocalDoc = withContext(Dispatchers.IO) {
        var name = "document"
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (n >= 0) name = c.getString(n) ?: name
            }
        }
        val mime = context.contentResolver.getType(uri) ?: app.docveta.android.data.Library.mimeOf(name)
        if (!name.contains('.')) name += "." + (android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin")
        add(name, mime, title, spaceId, source, null) { dest, _ ->
            context.contentResolver.openInputStream(uri)?.use { i -> dest.outputStream().use { o -> i.copyTo(o) } } ?: throw ApiException(0, "read", "Couldn't read that file")
        }
    }

    /**
     * Adds a file the app made itself (a scan). It is moved, not copied. With [ocrPages] (the scan's
     * pages, see [PhoneOcr]) the phone reads the text into the PDF before it's sent.
     */
    suspend fun enqueueFile(file: File, name: String, mime: String, spaceId: String?, source: String, title: String?, ocrPages: File? = null, ocrScript: String = "en"): LocalDoc = withContext(Dispatchers.IO) {
        add(name, mime, title, spaceId, source, if (ocrPages != null) "pending" else null, ocrScript) { dest, pages ->
            if (ocrPages != null && !ocrPages.renameTo(pages)) {
                ocrPages.copyRecursively(pages, overwrite = true)
                ocrPages.deleteRecursively()
            }
            move(file, dest)
        }
    }

    private fun add(name: String, mime: String, title: String?, spaceId: String?, source: String, ocr: String?, script: String = PhoneOcr.script(null), write: (File, File) -> Unit): LocalDoc {
        val to = sendTo(spaceId)
        // Without a server, or with one that can't read, nobody else reads the text: every file is read here.
        val read = to == null || (mime != "text/plain" && PhoneOcr.supported(context) && PhoneOcr.wanted(session.phoneOcr, session.serverReadsText))
        val d = library.add(name, mime, title, refOf(to), source, to, ocr = ocr ?: if (read) "pending" else null, ocrScript = script, write = write)
        LocalFiles.prepare(library, d.doc.id)
        schedule()
        return d
    }

    /** Sends documents that are only on this phone to a space of the account signed in now. */
    fun send(ids: List<String>, spaceId: String) {
        val to = sendTo(spaceId) ?: return
        ids.forEach { id ->
            library.change(id) { d ->
                // A half-finished upload to somewhere else doesn't count here.
                val elsewhere = d.sendTo != null && (d.sendTo.account != to.account || d.sendTo.spaceId != to.spaceId)
                d.copy(sendTo = to, serverId = if (elsewhere) null else d.serverId, doc = d.doc.copy(space = refOf(to)!!))
            }
            _items.update { l -> l.filterNot { it.localId == id } }
        }
        save()
        schedule()
    }

    /** Stops sending a document. It stays on this phone. */
    fun keepHere(id: String) {
        library.change(LOCAL + id) { it.copy(sendTo = null, doc = it.doc.copy(space = app.docveta.android.data.phoneSpace)) }
        forget(id)
    }

    fun retry(id: String, allowDuplicate: Boolean = false) {
        change(id) { it.copy(status = "queued", error = null, allowDuplicate = allowDuplicate || it.allowDuplicate, progress = 0f, tusUrl = if (allowDuplicate) null else it.tusUrl) }
        schedule()
    }

    /**
     * The same file is on the server already: that document gets this one's tags and notes, and
     * the details it doesn't have; then this copy isn't needed.
     */
    fun useExisting(id: String) {
        val item = _items.value.firstOrNull { it.id == id } ?: return
        library.change(item.localId) { it.copy(serverId = item.duplicateOfId) }
        change(id) { it.copy(status = "queued", error = null) }
        schedule()
    }

    fun clearFinished() {
        _items.update { l -> l.filter { it.status != "done" } }
        save()
    }

    /** The queue follows from the library: everything there that is to go to this account, and nothing else. */
    @Synchronized
    private fun fill() {
        val waiting = library.all().filter { phone.waits(it) }
        val have = _items.value.mapTo(HashSet()) { it.localId }
        val ids = waiting.mapTo(HashSet()) { it.doc.id }
        val new = waiting.filter { it.doc.id !in have }.map { d ->
            UploadItem(d.doc.id.removePrefix(LOCAL), name = d.doc.originalFilename, mime = d.doc.mimeType, size = d.doc.sizeBytes, title = d.doc.title, source = d.source, queuedAt = System.currentTimeMillis())
        }
        val kept = _items.value.filter { it.status == "done" || it.localId in ids }
        if (new.isEmpty() && kept.size == _items.value.size) return
        _items.value = kept + new
        save()
    }

    /** [now]: don't wait out the pause after a failed try (the connection is back). */
    fun schedule(now: Boolean = false) {
        fill()
        val wm = WorkManager.getInstance(context)
        if (library.all().any { it.ocr == "pending" }) {
            // Reading text needs no network: it runs now, even offline, and then hands over to the upload.
            val read = OneTimeWorkRequestBuilder<PhoneOcrWorker>().setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES).build()
            wm.enqueueUniqueWork("phone-ocr", ExistingWorkPolicy.KEEP, read)
        }
        if (session.localOnly || !session.signedIn) return
        fun send(name: String, req: OneTimeWorkRequest.Builder, net: NetworkType) = wm.enqueueUniqueWork(
            name, if (now) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE,
            req.setConstraints(Constraints.Builder().setRequiredNetworkType(net).build()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS).build(),
        )
        if (_items.value.any { it.status == "queued" }) send("uploads", OneTimeWorkRequestBuilder<UploadWorker>(), if (session.wifiOnlyUploads) NetworkType.UNMETERED else NetworkType.CONNECTED)
        // A few words each: these don't wait for Wi-Fi.
        if (phone.mirror?.changes?.value?.any { it.error == null } == true) send("changes", OneTimeWorkRequestBuilder<ChangesWorker>(), NetworkType.CONNECTED)
    }

    /**
     * Reads the text of new documents on the phone, when wanted and the phone can spare it; see
     * [PhoneOcr]. Returns true when some have to wait for that (battery saver, say).
     */
    suspend fun readText(): Boolean {
        var later = false
        val tried = HashSet<String>()
        while (true) {
            val d = library.all().firstOrNull { it.ocr == "pending" && it.doc.id !in tried } ?: break
            val id = d.doc.id
            tried += id
            val here = d.sendTo == null // no server will read it
            val pages = library.ocrPages(id)
            val wanted = session.phoneOcr != "off" && (here || PhoneOcr.wanted(session.phoneOcr, session.serverReadsText))
            val plain = d.doc.mimeType == "text/plain"
            if (here && wanted && !plain && PhoneOcr.supported(context) && !PhoneOcr.canRunNow(context)) {
                later = true
                continue
            }
            var text: List<app.docveta.android.data.PageText>? = null
            // Twice at most: a file that brings the reader (or the app) down must not do so for ever.
            if (wanted && d.ocrTries < 2 && (plain || PhoneOcr.canRunNow(context))) {
                library.change(id) { it.copy(ocrTries = it.ocrTries + 1) }
                phone.readingNow = id
                text = try {
                    if (pages.isDirectory) PhoneOcr.makeSearchable(context, pages, library.file(d), d.doc.title, d.ocrScript) else LocalFiles.read(context, library.file(d), d.doc.mimeType, d.ocrScript)
                } catch (e: CancellationException) {
                    library.change(id) { it.copy(ocrTries = it.ocrTries - 1) }
                    throw e
                } catch (e: Throwable) { // also running out of memory on a huge page
                    null
                } finally {
                    phone.readingNow = null
                }
            }
            if (text != null) library.setText(id, text)
            // Only if the upload hasn't given up waiting meanwhile.
            library.change(id) { if (it.ocr == "pending") it.copy(ocr = if (text != null) "done" else "skipped", doc = it.doc.copy(sizeBytes = library.file(it).length())) else it }
            pages.deleteRecursively()
        }
        schedule()
        return later
    }

    private val one = Mutex()

    /** Sends everything that's queued. Returns true when something should be tried again later (no network, say). */
    suspend fun process(): Boolean = one.withLock {
        val uploader = TusUploader(api)
        var retryLater = false
        fill()
        while (true) {
            // A scan whose text is still being read waits, but never for long: then it goes as it is.
            _items.value.filter { it.status == "queued" && System.currentTimeMillis() - it.queuedAt > OCR_PATIENCE_MS }.forEach { stale ->
                if (stale.localId != phone.readingNow) library.change(stale.localId) { if (it.ocr == "pending") it.copy(ocr = "skipped") else it }
            }
            val item = _items.value.firstOrNull { it.status == "queued" && library.get(it.localId)?.ocr != "pending" } ?: break
            val d = library.get(item.localId)
            if (d == null || !phone.waits(d)) {
                forget(item.id) // deleted, or kept on this phone after all
                continue
            }
            change(item.id) { it.copy(status = "uploading", error = null, title = d.doc.title) }
            try {
                val docId = d.serverId ?: uploadFile(uploader, item, d)
                if (docId == null) continue // it's a duplicate: the person decides
                finish(item.localId, docId)
                change(item.id) { it.copy(status = "done", progress = 1f, docId = docId, tusUrl = null) }
                phone.refreshLists()
            } catch (e: CancellationException) {
                // Android stopped the work (the Wi-Fi went, say): leave it queued for the next run,
                // not "uploading", which nothing would pick up again until the app restarts.
                change(item.id) { if (it.status == "uploading") it.copy(status = "queued") else it }
                throw e
            } catch (e: ApiException) {
                when {
                    e.isNetwork || e.status in 502..504 || e.status == 429 -> {
                        change(item.id) { it.copy(status = "queued", error = "Waiting for a connection") }
                        retryLater = true
                        break
                    }
                    e.isUnauthorized -> {
                        // Signed out: it carries on when this account signs in again.
                        change(item.id) { it.copy(status = "queued", error = "Please sign in again") }
                        break
                    }
                    else -> change(item.id) { it.copy(status = "error", error = e.message, tusUrl = if (e.status in 500..599) it.tusUrl else null) }
                }
            } catch (e: Exception) {
                // Anything else (the file can't be read, no server address any more): this one fails, the rest still go.
                change(item.id) { it.copy(status = "error", error = "Couldn't send this file") }
            }
        }
        if (_items.value.any { it.status == "queued" }) retryLater = true
        return retryLater
    }

    /** Uploads the file. Null when the server already has it: then the item says so. */
    private suspend fun uploadFile(uploader: TusUploader, item: UploadItem, d: LocalDoc): String? {
        val meta = buildMap {
            put("filename", d.doc.originalFilename)
            put("filetype", d.doc.mimeType)
            put("space_id", d.sendTo!!.spaceId)
            put("title", d.doc.title)
            if (d.source == "share" || d.source == "scan") put("source", d.source)
            if (item.allowDuplicate) put("allow_duplicate", "true")
        }
        var last = 0L
        val docId = try {
            uploader.upload(library.file(d), meta, item.tusUrl, onUrl = { u -> change(item.id) { it.copy(tusUrl = u) } }) { sent, total ->
                val now = System.currentTimeMillis()
                if (now - last > 250 || sent >= total) {
                    last = now
                    change(item.id) { it.copy(progress = if (total > 0) sent.toFloat() / total else 1f) }
                }
            }
        } catch (e: ApiException) {
            if (e.code != "duplicate_document") throw e
            val existing = e.extra["document_id"]
            // Our own upload got through the last time, only the answer didn't.
            if (existing != null && uploader.startedOver && e.extra["in_trash"] != "true") existing
            else {
                change(item.id) { it.copy(status = "duplicate", error = e.message, duplicateOfId = existing, duplicateTitle = e.extra["title"], duplicateInTrash = e.extra["in_trash"] == "true", tusUrl = null) }
                return null
            }
        }
        library.change(d.doc.id) { it.copy(serverId = docId) }
        return docId
    }

    /**
     * The server has the file: now the details and notes, then a last look that it is all there.
     * Only then does the copy on this phone go. Edits made meanwhile are sent too.
     */
    private suspend fun finish(localId: String, docId: String) {
        suspend fun ask(method: String, path: String, body: String? = null) = api.direct(ApiCall(method, path, emptyMap(), emptyList(), body, emptyMap()))
        suspend fun onServer() = AppJson.decodeFromString(Document.serializer(), ask("GET", "/documents/$docId"))
        val merging = _items.value.firstOrNull { it.localId == localId }?.duplicateOfId == docId
        repeat(5) {
            val d = library.get(localId) ?: return
            var details = PhoneSide.detailsOf(d)
            val now = onServer()
            // Stopped between moving it to the server's Trash and the end: nothing can be changed there.
            if (now.deletedAt != null && !merging) ask("POST", "/documents/$docId/restore")
            if (merging) {
                // Somebody's document already: only what it doesn't have yet.
                val set = buildSet {
                    add("title"); add("inbox")
                    if (now.documentDate != null) add("document_date")
                    if (now.correspondent != null) add("correspondent_name")
                    if (now.documentType != null) add("document_type_name")
                    if (now.physicalLocation.isNotBlank()) add("physical_location")
                    if (now.language.isNotBlank()) add("language")
                }
                details = kotlinx.serialization.json.JsonObject(details.filterKeys { it !in set })
            }
            if (details.isNotEmpty()) {
                val r = AppJson.decodeFromString(BulkResult.serializer(), ask("POST", "/documents/bulk", PhoneSide.updateBody(docId, details)))
                r.failed.firstOrNull()?.let { throw ApiException(422, "details", "The file is uploaded, but not its details: ${it.message}") }
            }
            if (d.notes.isNotEmpty()) {
                val there = AppJson.decodeFromString(Items.serializer(Note.serializer()), ask("GET", "/documents/$docId/notes")).items.mapTo(HashSet()) { it.body.trim() }
                d.notes.reversed().filter { it.body.trim() !in there }.forEach { n -> ask("POST", "/documents/$docId/notes", buildJsonObject { put("body", n.body) }.toString()) }
            }
            // The text this phone read, so that it can still be found where nothing reads scans.
            // The server keeps its own if it has any; one that doesn't know this yet says so.
            val text = library.text(localId).filter { it.text.isNotBlank() }
            if (text.isNotEmpty() && d.doc.mimeType != "text/plain") try {
                var room = 900_000 // the server takes 1 MB
                val pages = text.takeWhile { p -> room -= p.text.toByteArray().size + 40; room > 0 }
                if (pages.isNotEmpty()) ask("PUT", "/documents/$docId/pages", buildJsonObject {
                    put("pages", kotlinx.serialization.json.JsonArray(pages.map { p -> buildJsonObject { put("page_no", p.pageNo); put("text", p.text) } }))
                }.toString())
            } catch (e: ApiException) {
                if (e.isNetwork || e.status >= 500) throw e
            }
            val got = onServer()
            // The server keeps the original as it came: another size means it isn't this file.
            if (got.sizeBytes != library.file(d).length()) {
                library.change(localId) { it.copy(serverId = null) } // trying again sends the file anew
                throw ApiException(409, "incomplete", "The server's copy isn't complete. This one stays on the phone; try again.")
            }
            if (d.doc.deletedAt != null && !merging) ask("DELETE", "/documents/$docId")
            val done = library.finish(localId, d.doc.version, docId) { f ->
                // Stays openable offline, like any document opened on this phone.
                val copy = File(context.cacheDir, "docs/$docId-phone.${f.extension.ifEmpty { "bin" }}")
                copy.parentFile?.mkdirs()
                f.renameTo(copy)
            }
            if (done) {
                phone.mirror?.learn(listOf(if (merging) got else got.copy(deletedAt = d.doc.deletedAt)))
                session.movedDoc(localId, docId)
                return
            }
        }
        throw ApiException(0, "network", "Still being changed")
    }

    companion object {
        const val OCR_PATIENCE_MS = 10 * 60_000L
    }
}

class PhoneOcrWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result =
        if ((applicationContext as DocvetaApp).container.uploads.readText()) Result.retry() else Result.success()
}

class UploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as DocvetaApp
        if (!app.container.session.signedIn || app.container.session.localOnly) return Result.success()
        return if (app.container.uploads.process()) Result.retry() else Result.success()
    }
}

/** Sends the changes made while the server couldn't be reached. */
class ChangesWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = (applicationContext as DocvetaApp).container
        if (!c.session.signedIn || c.session.localOnly) return Result.success()
        return if (c.phone.sendChanges { c.api.direct(it) }) Result.success() else Result.retry()
    }
}
