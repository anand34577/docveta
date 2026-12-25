package app.docveta.android.data

import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** One request of the app, before it's known who answers it. */
class ApiCall(val method: String, val path: String, val query: Map<String, String?>, val multi: List<Pair<String, String>>, val body: String?, val headers: Map<String, String>) {
    val json: JsonObject by lazy { body?.takeIf { it.isNotBlank() }?.let { AppJson.parseToJsonElement(it) as? JsonObject } ?: JsonObject(emptyMap()) }
    val parts = path.trim('/').split('/')
    /** The same question gives the same key. */
    val key get() = path + "?" + query.entries.filter { !it.value.isNullOrEmpty() }.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" } + multi.joinToString("") { "&${it.first}=${it.second}" }
}

private fun needsServer(): Nothing = throw ApiException(501, "needs_server", "This needs a Docveta server. You can connect one in Settings.")
private fun offlineNow(): Nothing = throw ApiException(0, "network", "This needs the server, which can't be reached right now. Try again when you're connected.")
private fun gone(): Nothing = throw ApiException(404, "not_found", "Document not found")

private val taxonomies = setOf("tags", "correspondents", "document-types")

/**
 * Answers requests on the phone. The screens ask the same questions wherever a document is:
 * - documents kept on this phone ([Library]) are always answered here;
 * - without a server ([SessionStore.localOnly]) everything is;
 * - while the server can't be reached, from what was last seen of it ([Mirror]), and changes
 *   wait to be sent ([sendChanges]).
 */
class PhoneSide(private val session: SessionStore, val library: Library, private val accountsDir: File) {
    private val _reachable = MutableStateFlow(true)

    /** Whether the server answered last time. */
    val reachable: StateFlow<Boolean> = _reachable.asStateFlow()

    private val _refresh = MutableStateFlow(0)

    /** Goes up when lists may show something else now: back online, or changes were sent. */
    val refresh: StateFlow<Int> = _refresh.asStateFlow()

    private var open: Pair<String, Mirror>? = null

    /** The signed-in account's own store: another account on this phone never sees or sends its contents. */
    val mirror: Mirror?
        @Synchronized get() {
            val a = session.account ?: return null
            if (session.localOnly) return null
            open?.let { if (it.first == a) return it.second }
            val dir = MessageDigest.getInstance("SHA-256").digest(a.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
            return Mirror(File(accountsDir, dir)).also { open = a to it }
        }

    @Synchronized
    fun deleteMirror() {
        mirror?.delete()
        open = null
        library.forgetMoved()
    }

    fun reached(ok: Boolean) {
        val was = _reachable.value
        _reachable.value = ok
        if (ok && !was) refreshLists()
    }

    fun refreshLists() = _refresh.update { it + 1 }

    /* ------------------------------------------------------------ who answers */

    suspend fun send(call: ApiCall, network: suspend (ApiCall) -> String): String {
        var c = call
        // A document that has moved to the server since this screen opened: ask there.
        c.parts.getOrNull(1)?.let { id ->
            if (c.parts[0] == "documents" && id.startsWith(LOCAL)) library.movedTo(id)?.let { to -> c = ApiCall(c.method, c.path.replace(id, to), c.query, c.multi, c.body, c.headers) }
        }
        val aboutLocal = (c.parts[0] == "documents" && c.parts.getOrNull(1)?.startsWith(LOCAL) == true) || c.query["space_id"] == PHONE_SPACE || (c.json["space_id"] as? JsonPrimitive)?.contentOrNull == PHONE_SPACE
        if (session.localOnly || aboutLocal) return local(c) ?: needsServer()
        if (c.path == "/documents/bulk") return bulk(c, network)
        val answer = server(c, network)
        return if (c.path == "/documents" && c.method == "GET") withLocal(c, answer) else answer
    }

    private fun <T> json(s: KSerializer<T>, v: T) = AppJson.encodeToString(s, v)
    private inline fun <reified T> items(l: List<T>) = AppJson.encodeToString(Items.serializer(kotlinx.serialization.serializer<T>()), Items(l))

    /* ------------------------------------------------------------ documents on this phone */

    /** How a document here looks to the screens. */
    private fun view(d: LocalDoc): Document {
        val reading = d.ocr == "pending"
        return d.doc.copy(
            hasThumbnail = library.thumbnail(d.doc.id).isFile,
            noteCount = d.notes.size,
            status = if (reading) "processing" else d.doc.status,
            processingStage = if (reading) (if (d.doc.id == readingNow) "ocr" else "awaiting_ocr") else "",
            onPhone = when { session.localOnly -> ""; waits(d) -> "waiting"; else -> "only" },
        )
    }

    /** The document whose text is being read at the moment. */
    @Volatile
    var readingNow: String? = null

    /** On its way to the account that is signed in now. */
    fun waits(d: LocalDoc) = d.sendTo != null && d.sendTo.account == session.account && !session.localOnly

    private fun searchable(d: LocalDoc) = Searchable(view(d), library.text(d.doc.id).joinToString("\n") { it.text }, d.notes.joinToString("\n") { it.body })

    private fun findRef(kind: String, id: String): Ref? = library.find(kind, id) ?: mirror?.ref(kind, id)

    private fun update(id: String, u: JsonObject): Document {
        val d = library.change(id, edit = true) { d ->
            d.copy(doc = applyUpdate(d.doc, u, ::findRef) { k, n -> mirror?.takeIf { d.sendTo != null }?.named(k, n, d.sendTo?.spaceId) ?: library.named(k, n) })
        } ?: gone()
        return view(d)
    }

    private fun trash(id: String, on: Boolean) {
        library.change(id, edit = true) { it.copy(doc = it.doc.copy(deletedAt = if (on) Instant.now().toString() else null)) } ?: gone()
    }

    /** Called when a document's file goes for good, so that an upload of it is dropped too. */
    var onDeleted: (String) -> Unit = {}

    /** Called when there is something to do in the background: a change to send, a text to read. */
    var onWork: () -> Unit = {}

    private fun purge(id: String) {
        library.delete(id)
        onDeleted(id)
    }

    fun localMe(): Me = (session.localMe?.let { runCatching { AppJson.decodeFromString(Me.serializer(), it) }.getOrNull() } ?: Me(id = LOCAL + "me", email = "", displayName = "You", timezone = java.time.ZoneId.systemDefault().id))
        .copy(spaces = listOf(Space(PHONE_SPACE, "Personal", kind = "personal", role = "owner", memberCount = 1, documentCount = library.all().count { it.doc.deletedAt == null })))

    private fun local(c: ApiCall): String? {
        val p = c.parts
        val get = c.method == "GET"
        val id = p.getOrNull(1).orEmpty()
        return when {
            c.path == "/me" && get -> json(Me.serializer(), localMe())
            c.path == "/me" && c.method == "PATCH" -> {
                val old = AppJson.encodeToJsonElement(Me.serializer(), localMe()) as JsonObject
                session.localMe = JsonObject(old + c.json).toString()
                json(Me.serializer(), localMe())
            }
            c.path == "/documents" && get -> json(DocumentList.serializer(), searchLocally(library.all().map(::searchable), c.query, c.multi))
            c.path == "/documents/stats" -> json(Stats.serializer(), countLocally(library.all().map(::view)).copy(trashRetentionDays = 0))
            c.path == "/documents/bulk" -> json(BulkResult.serializer(), bulkLocal(c, ids(c)))
            c.path == "/trash" && c.method == "DELETE" -> "".also { library.all().filter { it.doc.deletedAt != null }.forEach { purge(it.doc.id) } }
            p.size == 1 && p[0] in taxonomies && get -> items(library.names(p[0]))
            p.size == 1 && p[0] in taxonomies && c.method == "POST" -> library.named(p[0], (c.json["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()).let { json(Taxonomy.serializer(), Taxonomy(it.id, PHONE_SPACE, it.name, it.color)) }
            p[0] == "documents" && id.startsWith(LOCAL) -> document(c, id, p.drop(2))
            // Nothing of the kind without a server: an empty list, not an error.
            get && p[0] in setOf("custom-fields", "saved-views", "collections", "reminders", "notifications") -> """{"items":[]}"""
            else -> null
        }
    }

    private fun document(c: ApiCall, id: String, rest: List<String>): String? {
        val d = library.get(id) ?: gone()
        return when {
            rest.isEmpty() && c.method == "GET" -> json(Document.serializer(), view(d))
            rest.isEmpty() && c.method == "PATCH" -> json(Document.serializer(), update(id, c.json))
            rest.isEmpty() && c.method == "DELETE" -> "".also { if (c.query["permanent"] == "true") purge(id) else trash(id, true) }
            rest == listOf("restore") -> "".also { trash(id, false) }
            rest == listOf("pages") -> items(library.text(id))
            rest == listOf("notes") && c.method == "GET" -> items(d.notes)
            rest == listOf("notes") && c.method == "POST" -> {
                val n = Note(LOCAL + UUID.randomUUID(), Ref(LOCAL + "me", session.userName ?: localMe().displayName), (c.json["body"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim(), Instant.now().toString(), canDelete = true)
                library.change(id, edit = true) { it.copy(notes = listOf(n) + it.notes) } ?: gone()
                json(Note.serializer(), n)
            }
            rest.size == 2 && rest[0] == "notes" && c.method == "DELETE" -> "".also { library.change(id, edit = true) { x -> x.copy(notes = x.notes.filterNot { it.id == rest[1] }) } }
            // Reading the text again: a scan's own pages are gone, so it's read from the file.
            rest == listOf("reprocess") -> "".also { library.change(id) { it.copy(ocr = "pending", ocrTries = 0) }; onWork() }
            else -> null
        }
    }

    private fun ids(c: ApiCall): List<String> {
        val ids = (c.json["ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        return when ((c.json["select"] as? JsonPrimitive)?.contentOrNull) {
            "inbox" -> library.all().filter { it.doc.inbox && it.doc.deletedAt == null }.map { it.doc.id }
            "failed" -> emptyList()
            else -> ids
        }
    }

    private fun bulkLocal(c: ApiCall, ids: List<String>): BulkResult = each(ids) { id ->
        when ((c.json["action"] as? JsonPrimitive)?.contentOrNull) {
            "update" -> update(id, c.json["update"] as? JsonObject ?: JsonObject(emptyMap()))
            "trash" -> trash(id, true)
            "restore" -> trash(id, false)
            "purge" -> purge(id)
            "reprocess" -> (library.change(id) { it.copy(ocr = "pending", ocrTries = 0) } ?: gone()).also { onWork() }
            else -> needsServer()
        }
    }

    private inline fun each(ids: List<String>, act: (String) -> Unit): BulkResult {
        val failed = ArrayList<BulkFailure>()
        for (id in ids) try {
            act(id)
        } catch (e: ApiException) {
            failed += BulkFailure(id, e.message)
        }
        return BulkResult(succeeded = ids.size - failed.size, failed = failed)
    }

    /** The first page of a list also shows what is still on this phone. */
    private fun withLocal(c: ApiCall, answer: String): String {
        if (!c.query["cursor"].isNullOrEmpty() || !c.query["collection_id"].isNullOrEmpty()) return answer
        val here = library.all()
        if (here.isEmpty()) return answer
        val found = searchLocally(here.map(::searchable), c.query + ("limit" to "200"), c.multi)
        if (found.items.isEmpty()) return answer
        val list = AppJson.decodeFromString(DocumentList.serializer(), answer)
        return json(DocumentList.serializer(), list.copy(items = found.items + list.items, total = list.total?.plus(found.total ?: 0)))
    }

    private suspend fun bulk(c: ApiCall, network: suspend (ApiCall) -> String): String {
        val select = (c.json["select"] as? JsonPrimitive)?.contentOrNull
        val (here, there) = if (select == null) ids(c).map { library.movedTo(it) ?: it }.partition { it.startsWith(LOCAL) } else ids(c) to emptyList()
        val mine = if (here.isEmpty()) BulkResult() else bulkLocal(c, here)
        if (select == null && there.isEmpty()) return json(BulkResult.serializer(), mine)
        val body = JsonObject(c.json + ("ids" to JsonArray(there.map { JsonPrimitive(it) }))).toString()
        val r = AppJson.decodeFromString(BulkResult.serializer(), server(ApiCall(c.method, c.path, c.query, c.multi, body, c.headers), network))
        return json(BulkResult.serializer(), BulkResult(mine.succeeded + r.succeeded, mine.failed + r.failed, r.remaining))
    }

    /** The file behind a download address, when it's on this phone. */
    fun localFile(path: String): File? {
        val p = path.trim('/').split('/')
        if (p.size != 3 || p[0] != "documents" || p[2] != "file" || !p[1].startsWith(LOCAL)) return null
        return library.get(p[1])?.let(library::file) ?: gone()
    }

    /* ------------------------------------------------------------ the server, or what is known of it */

    private suspend fun server(c: ApiCall, network: suspend (ApiCall) -> String): String {
        val m = mirror ?: return network(c)
        if (c.method != "GET" && (!_reachable.value || touches(c).any(m::hasChanges))) offlineChange(m, c)?.let { onWork(); return it }
        if (c.method == "GET" && !_reachable.value) offlineAnswer(m, c)?.let { return it }
        val answer = try {
            network(c)
        } catch (e: ApiException) {
            // A proxy answering for a server that's down is as unreachable as no network.
            if (!e.isNetwork && e.status !in 502..504) throw e
            reached(false)
            return (if (c.method == "GET") offlineAnswer(m, c) else offlineChange(m, c)?.also { onWork() }) ?: throw e
        }
        reached(true)
        return learn(m, c, answer)
    }

    /** The documents a change is about. */
    private fun touches(c: ApiCall): List<String> = when {
        c.path == "/documents/bulk" -> (c.json["ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        c.parts[0] == "documents" -> listOfNotNull(c.parts.getOrNull(1))
        else -> emptyList()
    }

    private val keepable = Regex("^(documents/(stats|[^/]+/(notes|pages|history|versions|suggestions))|collections|saved-views|custom-fields|reminders|notifications|users/directory|spaces/[^/]+/members)$")

    private fun learn(m: Mirror, c: ApiCall, answer: String): String {
        val path = c.path.trim('/')
        val p = c.parts
        runCatching {
            when {
                path == "documents" && c.method == "GET" -> {
                    if (!c.query["collection_id"].isNullOrEmpty()) m.keep(c.key, answer)
                    val l = AppJson.decodeFromString(DocumentList.serializer(), answer)
                    m.learn(l.items)
                    if (m.changes.value.isNotEmpty()) return json(DocumentList.serializer(), l.copy(items = l.items.map { m.withChanges(it) }))
                }
                p[0] == "documents" && (p.size == 2 && c.method in setOf("GET", "PATCH") || p.getOrNull(2) in setOf("asn", "unlock") && p.size == 3) && p[1] !in setOf("stats", "bulk", "merge") -> {
                    val d = AppJson.decodeFromString(Document.serializer(), answer)
                    m.learn(listOf(d))
                    if (m.hasChanges(d.id)) return json(Document.serializer(), m.withChanges(d))
                }
                p[0] == "documents" && p.size == 2 && c.method == "DELETE" -> m.data.docs[p[1]]?.let { d -> if (c.query["permanent"] == "true") m.forget(d.id) else m.learn(listOf(d.copy(deletedAt = Instant.now().toString()))) }
                p.size == 1 && p[0] in taxonomies && c.method == "GET" && c.query["space_id"].isNullOrEmpty() -> m.learnNames(p[0], AppJson.decodeFromString(Items.serializer(Taxonomy.serializer()), answer).items)
                p.size == 1 && p[0] in taxonomies && c.method == "POST" -> AppJson.decodeFromString(Taxonomy.serializer(), answer).let { t -> m.learnNames(p[0], m.data.names[p[0]].orEmpty().filterNot { it.id == t.id } + t) }
                c.method == "GET" && keepable.matches(path) -> {
                    m.keep(c.key, answer)
                    if (p.getOrNull(2) == "notes") return withNotes(m, p[1], answer)
                }
            }
        }
        return answer
    }

    private fun withNotes(m: Mirror, docId: String, answer: String): String {
        val waiting = m.changes.value.filter { it.docId == docId && it.kind == "note" }
        if (waiting.isEmpty()) return answer
        val sent = AppJson.decodeFromString(Items.serializer(Note.serializer()), answer).items
        return items(waiting.reversed().map { Note(LOCAL + it.id, Ref("", session.userName.orEmpty()), it.note, it.at, canDelete = true) } + sent)
    }

    /** The Inbox is only what the person can review: documents in spaces they can edit. */
    private fun seen(m: Mirror, editable: Boolean): List<Document> {
        if (!editable) return m.documents()
        val ids = Repository.meOf(session)?.spaces.orEmpty().filter { it.canWrite }.mapTo(HashSet()) { it.id }
        return m.documents().filter { it.space.id in ids }
    }

    private fun offlineAnswer(m: Mirror, c: ApiCall): String? {
        val p = c.parts
        return when {
            c.path == "/me" -> session.cachedMe
            c.path == "/documents" -> when {
                !c.query["collection_id"].isNullOrEmpty() -> m.kept(c.key)
                m.empty -> null
                else -> json(DocumentList.serializer(), searchLocally(seen(m, c.query["inbox"] == "true").map { Searchable(it) }, c.query, c.multi))
            }
            p[0] == "documents" && p.size == 2 && p[1] != "stats" -> m.document(p[1])?.let { json(Document.serializer(), it) }
            c.path == "/documents/stats" -> if (m.empty) null else countLocally(m.documents()).let { json(Stats.serializer(), it.copy(inbox = seen(m, true).count { d -> d.inbox && d.deletedAt == null }, ocrAvailable = session.serverReadsText)) }
            p.size == 1 && p[0] in taxonomies -> if (m.empty) null else items(m.names(p[0], c.query["space_id"]))
            p[0] == "documents" && p.getOrNull(2) == "notes" -> withNotes(m, p[1], m.kept(c.key) ?: """{"items":[]}""")
            else -> m.kept(c.key)
        }
    }

    /** Keeps a change to send later. Null when it's one only the server can make. */
    private fun offlineChange(m: Mirror, c: ApiCall): String? {
        val p = c.parts
        if (p.size == 1 && p[0] in taxonomies && c.method == "POST") {
            val space = (c.json["space_id"] as? JsonPrimitive)?.contentOrNull
            val r = m.named(p[0], (c.json["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(), space)
            return json(Taxonomy.serializer(), Taxonomy(r.id, space.orEmpty(), r.name, r.color))
        }
        if (c.path == "/documents/bulk") return bulkOffline(m, c)
        if (p[0] != "documents" || p.size < 2) return null
        val d = m.document(p[1]) ?: return null
        val rest = p.drop(2)
        return when {
            rest.isEmpty() && c.method == "PATCH" -> { if ("space_id" in c.json) offlineNow(); m.change(d, "update", c.json); json(Document.serializer(), m.document(d.id)!!) }
            rest.isEmpty() && c.method == "DELETE" && c.query["permanent"] != "true" -> { m.change(d, "trash"); "" }
            rest == listOf("restore") -> { m.change(d, "restore"); "" }
            rest == listOf("notes") && c.method == "POST" -> {
                m.change(d, "note", note = (c.json["body"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                m.changes.value.last { it.docId == d.id && it.kind == "note" }.let { json(Note.serializer(), Note(LOCAL + it.id, Ref("", session.userName.orEmpty()), it.note, it.at, canDelete = true)) }
            }
            // A note that hasn't been sent yet is simply taken back.
            rest.size == 2 && rest[0] == "notes" && rest[1].startsWith(LOCAL) && c.method == "DELETE" -> { m.done(rest[1].removePrefix(LOCAL)); "" }
            else -> null
        }
    }

    private fun bulkOffline(m: Mirror, c: ApiCall): String? {
        val action = (c.json["action"] as? JsonPrimitive)?.contentOrNull
        val update = c.json["update"] as? JsonObject ?: JsonObject(emptyMap())
        if (action !in setOf("update", "trash", "restore") || "space_id" in update) return null
        val ids = when ((c.json["select"] as? JsonPrimitive)?.contentOrNull) {
            null -> touches(c)
            "inbox" -> seen(m, true).filter { it.inbox && it.deletedAt == null }.map { it.id }
            else -> return null
        }
        return json(BulkResult.serializer(), each(ids) { id -> m.change(m.document(id) ?: throw ApiException(404, "not_found", "Not on this phone. Try again when the server can be reached."), action!!, update) })
    }

    /* ------------------------------------------------------------ keeping up with the server */

    private val syncing = Mutex()

    /**
     * Fetches the details of the account's documents, so they can be found offline. Usually only
     * what changed since last time; once a day everything, to notice what was deleted.
     */
    suspend fun fetchAll(network: suspend (ApiCall) -> String): Unit = syncing.withLock {
        val m = mirror ?: return
        for (k in taxonomies) m.learnNames(k, AppJson.decodeFromString(Items.serializer(Taxonomy.serializer()), network(ApiCall("GET", "/$k", emptyMap(), emptyList(), null, emptyMap()))).items)
        val start = Instant.now()
        val full = m.data.fullAt.isEmpty() || runCatching { Instant.parse(m.data.fullAt).plusSeconds(86_400).isBefore(start) }.getOrDefault(true)
        val all = LinkedHashMap<String, Document>()
        var complete = true
        for (trash in listOf(false, true)) {
            var cursor: String? = null
            do {
                val q = mapOf("limit" to "200", "sort" to "-updated", "trash" to if (trash) "true" else null, "cursor" to cursor)
                val l = AppJson.decodeFromString(DocumentList.serializer(), network(ApiCall("GET", "/documents", q, emptyList(), null, emptyMap())))
                val known = l.items.isNotEmpty() && l.items.all { d -> m.data.docs[d.id]?.let { it.version == d.version && it.updatedAt == d.updatedAt && it.status == d.status } == true }
                l.items.forEach { all[it.id] = it }
                if (!full) m.learn(l.items)
                cursor = l.nextCursor
                if (all.size >= MAX_DOCS) { complete = cursor == null; break }
            } while (cursor != null && (full || !known))
        }
        if (full && complete) m.replaceAll(all.values.toList(), start.toString())
        else if (full) { m.learn(all.values.toList()); m.replaceAll(m.data.docs.values.toList(), start.toString()) }
        m.save()
    }

    private val sending = Mutex()

    /**
     * Sends the changes made offline, in order. One the server refuses, or that would undo
     * somebody else's change to the same detail, stays with the reason until the person decides;
     * later changes to that document wait behind it. Returns false when it should be tried again later.
     */
    suspend fun sendChanges(network: suspend (ApiCall) -> String): Boolean = sending.withLock {
        val m = mirror ?: return true
        val stuck = m.changes.value.filter { it.error != null }.mapTo(HashSet()) { it.docId }
        var any = false
        try {
            while (true) {
                val c = m.changes.value.firstOrNull { it.docId !in stuck } ?: return true
                try {
                    val problem = sendOne(m, c, network)
                    if (problem == null) { m.done(c.id); any = true }
                    else { stuck += c.docId; m.update(c.id) { problem } }
                } catch (e: ApiException) {
                    // Not now (no connection, the server is busy or restarting, signed out): it stays as it is.
                    if (e.isNetwork || e.status >= 500 || e.status == 401 || e.status == 429 || e.status == 408) {
                        if (e.isNetwork || e.status in 502..504) reached(false)
                        return false
                    }
                    stuck += c.docId
                    m.update(c.id) { it.copy(error = if (e.status == 404) "This document is no longer on the server." else e.message) }
                }
            }
            @Suppress("UNREACHABLE_CODE") true
        } finally {
            if (any) refreshLists()
        }
    }

    /** Null when the server has it; otherwise the change with what's wrong. */
    private suspend fun sendOne(m: Mirror, c: Change, network: suspend (ApiCall) -> String): Change? {
        suspend fun ask(method: String, path: String, body: String? = null) = network(ApiCall(method, path, emptyMap(), emptyList(), body, emptyMap()))
        suspend fun fresh() = AppJson.decodeFromString(Document.serializer(), ask("GET", "/documents/${c.docId}"))
        when (c.kind) {
            "update" -> {
                if (!c.force) {
                    val theirs = conflicts(c, fresh())
                    if (theirs.isNotEmpty()) return c.copy(error = "Somebody else changed this meanwhile.", theirs = theirs)
                }
                val r = AppJson.decodeFromString(BulkResult.serializer(), ask("POST", "/documents/bulk", updateBody(c.docId, c.update)))
                r.failed.firstOrNull()?.let { return c.copy(error = it.message.ifBlank { "The server didn't accept this change." }) }
                m.learn(listOf(fresh()))
            }
            "trash" -> { ask("DELETE", "/documents/${c.docId}"); m.data.docs[c.docId]?.let { m.learn(listOf(it.copy(deletedAt = c.at))) } }
            "restore" -> { ask("POST", "/documents/${c.docId}/restore"); m.data.docs[c.docId]?.let { m.learn(listOf(it.copy(deletedAt = null))) } }
            "note" -> {
                // It may have arrived the last time, with the answer lost on the way back.
                val there = AppJson.decodeFromString(Items.serializer(Note.serializer()), ask("GET", "/documents/${c.docId}/notes")).items
                if (there.none { it.body.trim() == c.note.trim() && sentSince(it, c.at) }) ask("POST", "/documents/${c.docId}/notes", buildJsonObject { put("body", c.note) }.toString())
            }
        }
        return null
    }

    fun keepMine(id: String) { mirror?.update(id) { it.copy(error = null, theirs = null, force = true) } }

    /** Gives up a change: the document shows what the server has again. */
    fun dropChange(id: String) {
        mirror?.done(id)
        refreshLists()
    }

    companion object {
        /** ponytail: the details of the 10,000 last changed documents are kept offline; page through a database if anyone has more. */
        const val MAX_DOCS = 10_000

        fun updateBody(id: String, update: JsonObject) = buildJsonObject {
            putJsonArray("ids") { add(JsonPrimitive(id)) }
            put("action", "update")
            put("update", update)
        }.toString()

        /** Whether [n] was written at or after [at] (with some room for clocks that differ). */
        fun sentSince(n: Note, at: String) = runCatching { Instant.parse(n.createdAt).plusSeconds(300).isAfter(Instant.parse(at)) }.getOrDefault(true)

        /** What the server still has to be told about a document that was added here, besides its file. */
        fun detailsOf(d: LocalDoc): JsonObject = buildJsonObject {
            put("title", d.doc.title)
            d.doc.documentDate?.let { put("document_date", it.take(10)) }
            d.doc.correspondent?.let { put("correspondent_name", it.name) }
            d.doc.documentType?.let { put("document_type_name", it.name) }
            if (d.doc.tags.isNotEmpty()) putJsonArray("add_tag_names") { d.doc.tags.forEach { add(JsonPrimitive(it.name)) } }
            if (d.doc.language.isNotBlank()) put("language", d.doc.language)
            if (d.doc.physicalLocation.isNotBlank()) put("physical_location", d.doc.physicalLocation)
            if (!d.doc.inbox) put("inbox", false)
        }
    }
}
