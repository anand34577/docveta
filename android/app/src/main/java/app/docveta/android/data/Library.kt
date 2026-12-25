package app.docveta.android.data

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Ids of things made on this phone start like this, so they can never be taken for the server's. */
const val LOCAL = "local-"

/** The one space there is without a server. */
const val PHONE_SPACE = "local-space"
val phoneSpace = Ref(PHONE_SPACE, "This phone")

/** Where a document on this phone is to be sent. Only while signed in as [account] (see [SessionStore.account]). */
@Serializable
data class SendTo(val account: String, val spaceId: String, val spaceName: String = "", val allowDuplicate: Boolean = false)

/** A document whose file is on this phone, not (yet) on a server. */
@Serializable
data class LocalDoc(
    val doc: Document,
    /** The file's name in the document's folder. */
    val file: String,
    val notes: List<Note> = emptyList(),
    val source: String = "web",
    val sendTo: SendTo? = null,
    /** Set once the server has the file; its details and notes may still have to follow. */
    val serverId: String? = null,
    /** Reading its text on the phone: pending | done | skipped. */
    val ocr: String? = null,
    val ocrScript: String = "en",
    val ocrTries: Int = 0,
)

/** Writes [text] so that a crash or a flat battery leaves the old contents or the new, never half. */
fun writeSafely(f: File, text: String) {
    f.parentFile?.mkdirs()
    val tmp = File(f.path + ".tmp")
    FileOutputStream(tmp).use { it.write(text.toByteArray()); it.flush(); it.fd.sync() }
    if (!tmp.renameTo(f)) {
        tmp.copyTo(f, overwrite = true)
        tmp.delete()
    }
}

fun safeFileName(name: String): String = name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().trimStart('.').let { if (it.length > 120) it.take(100) + "." + it.substringAfterLast('.').take(10) else it }.ifBlank { "document" }

private fun str(e: JsonElement?) = (e as? JsonPrimitive)?.contentOrNull
private fun strings(e: JsonElement?) = (e as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

private fun invalid(field: String, message: String): Nothing = throw ApiException(422, "validation", message, listOf(FieldProblem(field, message)))

/**
 * Applies an update (the body of PATCH /documents/{id}, or a bulk one that goes by name) to [d],
 * as the server would. [find] looks up a tag, sender or type by kind and id, [named] by name.
 */
fun applyUpdate(d: Document, u: JsonObject, find: (kind: String, id: String) -> Ref?, named: (kind: String, name: String) -> Ref): Document {
    var r = d
    fun ref(kind: String, id: String) = find(kind, id) ?: invalid(kind, "That name no longer exists. Choose it again.")
    for ((k, v) in u) {
        r = when (k) {
            "title" -> r.copy(title = str(v)?.trim()?.ifEmpty { null } ?: invalid("title", "Enter a title"))
            "document_date" -> r.copy(documentDate = str(v)?.let { s -> runCatching { LocalDate.parse(s.take(10)).toString() }.getOrNull() ?: invalid("document_date", "That isn't a date") })
            "correspondent_id" -> r.copy(correspondent = str(v)?.let { ref("correspondents", it) })
            "document_type_id" -> r.copy(documentType = str(v)?.let { ref("document-types", it) })
            "correspondent_name" -> r.copy(correspondent = str(v)?.trim()?.ifEmpty { null }?.let { named("correspondents", it) })
            "document_type_name" -> r.copy(documentType = str(v)?.trim()?.ifEmpty { null }?.let { named("document-types", it) })
            "tag_ids" -> r.copy(tags = strings(v).distinct().map { ref("tags", it) })
            "add_tag_names" -> r.copy(tags = (r.tags + strings(v).map { named("tags", it) }).distinctBy { it.name.lowercase() })
            "remove_tag_names" -> strings(v).map { it.lowercase() }.let { gone -> r.copy(tags = r.tags.filterNot { it.name.lowercase() in gone }) }
            "language" -> r.copy(language = str(v).orEmpty())
            "physical_location" -> r.copy(physicalLocation = str(v).orEmpty())
            "inbox" -> r.copy(inbox = (v as? JsonPrimitive)?.booleanOrNull ?: r.inbox)
            "custom_fields" -> (v as? JsonObject)?.entries?.fold(r) { x, (id, value) ->
                val rest = x.customFields.filterNot { it.fieldId == id }
                val old = x.customFields.firstOrNull { it.fieldId == id } ?: CustomValue(id, "")
                x.copy(customFields = if (value is JsonNull) rest else rest + old.copy(value = value))
            } ?: r
            else -> throw ApiException(501, "needs_server", "This needs the server. Try again when it can be reached.")
        }
    }
    return r
}

/**
 * The documents kept on this phone: everything added without a server, and what waits to be sent
 * to one. This is the only copy there is, so every document has a folder of its own (file, details,
 * text), is written before it is listed, and is removed only when the person deletes it or the
 * server has confirmed it holds all of it ([finish]).
 */
class Library(private val root: File, private val now: () -> String = { Instant.now().toString() }) {
    private val docs = LinkedHashMap<String, LocalDoc>()
    private val texts = HashMap<String, List<PageText>>()

    /** Names made here that no document uses (yet). */
    private var extra: Map<String, List<String>> = emptyMap()

    /** Documents that have moved to the server: the id they had here, and their new one. */
    private var moved: Map<String, String> = emptyMap()

    private val _changes = MutableStateFlow(0)

    /** Goes up with every change, for screens to refresh. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private val extraFile = File(root, "names.json")
    private val movedFile = File(root, "moved.json")

    init {
        root.mkdirs()
        load()
    }

    private fun load() {
        extra = runCatching { AppJson.decodeFromString(namesSerializer, extraFile.readText()) }.getOrDefault(emptyMap())
        moved = runCatching { AppJson.decodeFromString(MapSerializer(String.serializer(), String.serializer()), movedFile.readText()) }.getOrDefault(emptyMap())
        root.listFiles { f -> f.isDirectory }?.forEach { dir ->
            when {
                dir.name.startsWith(NEW) -> dir.deleteRecursively() // never finished being added; whoever added it was told so
                dir.name.startsWith(GONE) -> dir.deleteRecursively()
                dir.name.startsWith(LOCAL) -> read(dir)?.let { docs[dir.name] = it }
            }
        }
    }

    private fun read(dir: File): LocalDoc? {
        texts[dir.name] = runCatching { AppJson.decodeFromString(ListSerializer(PageText.serializer()), File(dir, TEXT).readText()) }.getOrDefault(emptyList())
        runCatching { AppJson.decodeFromString(LocalDoc.serializer(), File(dir, DETAILS).readText()) }.getOrNull()?.let { if (File(dir, it.file).isFile) return it }
        // The details can't be read, but the file is still there: show it rather than lose it.
        val f = dir.listFiles { x -> x.isFile && x.name !in setOf(DETAILS, TEXT, THUMB) && !x.name.endsWith(".tmp") && !x.name.endsWith(".part") }?.firstOrNull() ?: return null
        val at = Instant.ofEpochMilli(f.lastModified()).toString()
        return LocalDoc(newDocument(dir.name, f.name.substringBeforeLast('.'), mimeOf(f.name), f, at), f.name)
    }

    private fun newDocument(id: String, title: String, mime: String, f: File, at: String) = Document(
        id = id, space = phoneSpace, title = title, addedAt = at, updatedAt = at, inbox = true, mimeType = mime, sizeBytes = f.length(), originalFilename = f.name,
    )

    private fun changed() = _changes.update { it + 1 }

    private fun save(d: LocalDoc) {
        writeSafely(File(folder(d.doc.id), DETAILS), AppJson.encodeToString(LocalDoc.serializer(), d))
        docs[d.doc.id] = d
        changed()
    }

    fun folder(id: String) = File(root, id)

    @Synchronized
    fun get(id: String): LocalDoc? = docs[id]

    @Synchronized
    fun all(): List<LocalDoc> = docs.values.toList()

    @Synchronized
    fun text(id: String): List<PageText> = texts[id].orEmpty()

    fun file(d: LocalDoc) = File(folder(d.doc.id), d.file)
    fun thumbnail(id: String) = File(folder(id), THUMB)

    /** Scanned pages kept beside the document until their text has been read. */
    fun ocrPages(id: String) = File(folder(id), PAGES)

    /**
     * Adds a document. [write] puts its file in place; if that fails (the phone is full, the other
     * app stops giving it) nothing is added and the error is passed on.
     */
    fun add(name: String, mime: String, title: String?, space: Ref?, source: String, sendTo: SendTo?, id: String = LOCAL + UUID.randomUUID(), ocr: String? = null, ocrScript: String = "en", write: (File, File) -> Unit): LocalDoc {
        val tmp = File(root, NEW + id).apply { deleteRecursively(); mkdirs() }
        try {
            val f = File(tmp, safeFileName(name))
            write(f, File(tmp, PAGES))
            if (!f.isFile || f.length() == 0L) throw ApiException(0, "empty", "The file is empty")
            FileOutputStream(f, true).use { it.fd.sync() }
            val at = now()
            val doc = newDocument(id, title?.trim()?.ifEmpty { null } ?: name.substringBeforeLast('.'), mime, f, at).copy(space = space ?: phoneSpace)
            val d = LocalDoc(doc, f.name, source = source, sendTo = sendTo, ocr = ocr, ocrScript = ocrScript)
            writeSafely(File(tmp, DETAILS), AppJson.encodeToString(LocalDoc.serializer(), d))
            if (!tmp.renameTo(folder(id))) throw ApiException(0, "storage", "Couldn't save the file. The phone may be out of space.")
            synchronized(this) { docs[id] = d }
            changed()
            return d
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Changes a document; [edit] false for bookkeeping that isn't the person's change. Null when it's no longer here. */
    @Synchronized
    fun change(id: String, edit: Boolean = false, f: (LocalDoc) -> LocalDoc): LocalDoc? {
        val old = docs[id] ?: return null
        var new = f(old)
        if (new == old) return old
        if (edit) new = new.copy(doc = new.doc.copy(version = old.doc.version + 1, updatedAt = now()))
        save(new)
        return new
    }

    @Synchronized
    fun setText(id: String, pages: List<PageText>) {
        if (id !in docs) return
        writeSafely(File(folder(id), TEXT), AppJson.encodeToString(ListSerializer(PageText.serializer()), pages))
        texts[id] = pages
        changed()
    }

    /** Deletes a document for good. */
    @Synchronized
    fun delete(id: String) {
        docs.remove(id) ?: return
        texts.remove(id)
        remove(id)
        changed()
    }

    private fun remove(id: String) {
        // Renamed first, so that being stopped half-way can't leave a folder that looks like a document.
        val gone = File(root, GONE + id)
        if (folder(id).renameTo(gone)) gone.deleteRecursively() else folder(id).deleteRecursively()
    }

    /**
     * The server has the document as it was at [version]: it's no longer kept here. False, and
     * nothing happens, when it was changed since: those changes still have to be sent.
     * [keepCopy] may take the file (for viewing it offline).
     */
    @Synchronized
    fun finish(id: String, version: Int, serverId: String, keepCopy: (File) -> Unit = {}): Boolean {
        val d = docs[id] ?: return true
        if (d.doc.version != version) return false
        moved = (moved + (id to serverId)).entries.toList().takeLast(500).associate { it.key to it.value }
        writeSafely(movedFile, AppJson.encodeToString(MapSerializer(String.serializer(), String.serializer()), moved))
        runCatching { keepCopy(file(d)) }
        docs.remove(id)
        texts.remove(id)
        remove(id)
        changed()
        return true
    }

    /** Where a document that was here has gone, if it has. */
    @Synchronized
    fun movedTo(id: String): String? = if (id in docs) null else moved[id]

    /** Forgets where documents went: ids of an account that has been signed out. */
    @Synchronized
    fun forgetMoved() {
        moved = emptyMap()
        movedFile.delete()
    }

    /* ------------------------------------------------------------ names */

    /** The same name always gets the same id here. */
    fun idOf(kind: String, name: String) = LOCAL + kind + "-" + UUID.nameUUIDFromBytes(name.trim().lowercase().toByteArray())

    private fun refs(d: Document, kind: String) = when (kind) {
        "tags" -> d.tags
        "correspondents" -> listOfNotNull(d.correspondent)
        else -> listOfNotNull(d.documentType)
    }

    /** Tags, senders or types: those in use here and those made here, by name. */
    @Synchronized
    fun names(kind: String): List<Taxonomy> {
        val used = docs.values.filter { it.doc.deletedAt == null }.flatMap { refs(it.doc, kind) }
        val byName = used.groupBy { it.name.lowercase() }
        val all = (docs.values.flatMap { refs(it.doc, kind) }.map { it.name } + extra[kind].orEmpty()).distinctBy { it.lowercase() }
        return all.map { n ->
            val same = byName[n.lowercase()].orEmpty()
            Taxonomy(same.firstOrNull()?.id ?: idOf(kind, n), PHONE_SPACE, n, same.firstOrNull()?.color.orEmpty(), same.size)
        }.sortedBy { it.name.lowercase() }
    }

    @Synchronized
    fun find(kind: String, id: String): Ref? =
        names(kind).firstOrNull { it.id == id || idOf(kind, it.name) == id }?.let { Ref(id, it.name, it.color) }

    @Synchronized
    fun named(kind: String, name: String): Ref {
        val n = name.trim()
        if (n.isEmpty()) invalid("name", "Enter a name")
        names(kind).firstOrNull { it.name.equals(n, ignoreCase = true) }?.let { return Ref(it.id, it.name, it.color) }
        extra = extra + (kind to extra[kind].orEmpty() + n)
        writeSafely(extraFile, AppJson.encodeToString(namesSerializer, extra))
        return Ref(idOf(kind, n), n)
    }

    /* ------------------------------------------------------------ a copy of everything */

    /** Writes every document into a ZIP: a folder each, with the file as it is, its details and its text. */
    fun export(out: OutputStream): Int {
        val list = all()
        ZipOutputStream(out.buffered()).use { zip ->
            zip.setLevel(1) // mostly PDFs and pictures, which don't get smaller
            for (d in list) {
                val dir = safeFileName(d.doc.title).trimEnd('.', ' ').take(60) + " " + d.doc.id.removePrefix(LOCAL).take(8)
                fun put(name: String, write: (OutputStream) -> Unit) {
                    zip.putNextEntry(ZipEntry("$dir/$name"))
                    write(zip)
                    zip.closeEntry()
                }
                put(d.file) { o -> file(d).inputStream().use { it.copyTo(o) } }
                put(DETAILS) { it.write(AppJson.encodeToString(LocalDoc.serializer(), d).toByteArray()) }
                put(TEXT) { it.write(AppJson.encodeToString(ListSerializer(PageText.serializer()), text(d.doc.id)).toByteArray()) }
                if (thumbnail(d.doc.id).isFile) put(THUMB) { o -> thumbnail(d.doc.id).inputStream().use { it.copyTo(o) } }
            }
        }
        return list.size
    }

    /** Brings back the documents of a ZIP made by [export]. Those still here are left alone. Returns added and skipped. */
    fun import(input: InputStream): Pair<Int, Int> {
        val tmp = File(root, NEW + "import").apply { deleteRecursively(); mkdirs() }
        var added = 0
        var skipped = 0
        try {
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val parts = e.name.split('/')
                    // Exactly folder/file, and never a name that could point out of the folder.
                    if (e.isDirectory || parts.size != 2 || parts.any { it.isEmpty() || it != safeFileName(it) }) continue
                    File(tmp, parts[0]).apply { mkdirs() }.resolve(parts[1]).outputStream().use { zip.copyTo(it) }
                }
            }
            for (dir in tmp.listFiles().orEmpty()) {
                val d = runCatching { AppJson.decodeFromString(LocalDoc.serializer(), File(dir, DETAILS).readText()) }.getOrNull() ?: continue
                val id = d.doc.id
                if (d.file != safeFileName(d.file) || !File(dir, d.file).isFile || !Regex("$LOCAL[0-9a-f-]{36}").matches(id)) continue
                if (get(id) != null || movedTo(id) != null) { skipped++; continue }
                // Where it was to be sent belongs to the phone the copy was made on.
                val here = d.copy(sendTo = null, serverId = null, doc = d.doc.copy(space = phoneSpace), ocr = d.ocr.takeIf { it != "pending" } ?: if (d.ocr == null) null else "pending")
                writeSafely(File(dir, DETAILS), AppJson.encodeToString(LocalDoc.serializer(), here))
                if (!dir.renameTo(folder(id))) throw ApiException(0, "storage", "Couldn't save the files. The phone may be out of space.")
                synchronized(this) { read(folder(id))?.let { docs[id] = it } }
                added++
            }
        } finally {
            tmp.deleteRecursively()
        }
        if (added > 0) changed()
        if (added == 0 && skipped == 0) throw ApiException(422, "not_a_copy", "That file isn't a copy made by Docveta on a phone")
        return added to skipped
    }

    companion object {
        private const val DETAILS = "doc.json"
        private const val TEXT = "text.json"
        private const val THUMB = "thumb.jpg"
        private const val PAGES = "pages"
        private const val NEW = ".new-"
        private const val GONE = ".gone-"
        private val namesSerializer = MapSerializer(String.serializer(), ListSerializer(String.serializer()))

        fun mimeOf(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
            "pdf" -> "application/pdf"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            "tif", "tiff" -> "image/tiff"
            "txt", "csv", "md" -> "text/plain"
            else -> "application/octet-stream"
        }
    }
}
