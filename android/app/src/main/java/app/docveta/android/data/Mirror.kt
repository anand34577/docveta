package app.docveta.android.data

import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What the phone remembers of the server's documents: enough to list, search and edit them offline. */
@Serializable
data class MirrorData(
    val docs: Map<String, Document> = emptyMap(),
    val names: Map<String, List<Taxonomy>> = emptyMap(),
    /** When the whole list was last gone through (ISO time), to notice what was deleted. */
    val fullAt: String = "",
)

/** A change made while the server couldn't be reached, in the order they were made. */
@Serializable
data class Change(
    val id: String,
    val docId: String,
    /** The document's title, to say what this is about. */
    val title: String,
    /** update | trash | restore | note */
    val kind: String,
    /** For an update: the new values, with names instead of ids (the body of a bulk update). */
    val update: JsonObject = JsonObject(emptyMap()),
    /** The values the person saw when changing them, to notice somebody else's change. */
    val base: JsonObject = JsonObject(emptyMap()),
    val note: String = "",
    val at: String = "",
    /** Why the server didn't take it. It then waits for the person to decide. */
    val error: String? = null,
    /** The details somebody else changed meanwhile, with their values. */
    val theirs: JsonObject? = null,
    /** The person chose to send it anyway. */
    val force: Boolean = false,
)

private val scalars = setOf("title", "document_date", "correspondent_name", "document_type_name", "language", "physical_location")

/** The current value of what an update changes, in the update's own terms. */
fun valuesOf(d: Document, update: JsonObject): JsonObject {
    fun s(v: String?): JsonElement = if (v.isNullOrEmpty()) JsonNull else JsonPrimitive(v)
    return JsonObject(update.keys.mapNotNull { k ->
        k to when (k) {
            "title" -> s(d.title)
            "document_date" -> s(d.documentDate?.take(10))
            "correspondent_name" -> s(d.correspondent?.name)
            "document_type_name" -> s(d.documentType?.name)
            "language" -> s(d.language)
            "physical_location" -> s(d.physicalLocation)
            "custom_fields" -> JsonObject((update[k] as? JsonObject)?.keys.orEmpty().associateWith { f -> d.customFields.firstOrNull { it.fieldId == f }?.value ?: JsonNull })
            else -> return@mapNotNull null
        }
    }.toMap())
}

private fun same(a: JsonElement?, b: JsonElement?): Boolean {
    fun n(e: JsonElement?) = if (e is JsonPrimitive) e.contentOrNull?.trim()?.ifEmpty { null } else e
    return n(a) == n(b)
}

/** The details in [c] that hold something on the server other than what the person saw, and other than what they want. */
fun conflicts(c: Change, now: Document): JsonObject {
    val current = valuesOf(now, c.update)
    val out = LinkedHashMap<String, JsonElement>()
    for ((k, v) in current) {
        if (k in scalars) {
            if (!same(v, c.base[k]) && !same(v, c.update[k])) out[k] = v
        } else if (v is JsonObject) {
            val want = c.update[k] as? JsonObject
            val saw = c.base[k] as? JsonObject
            v.filter { (f, x) -> !same(x, saw?.get(f)) && !same(x, want?.get(f)) }.takeIf { it.isNotEmpty() }?.let { out[k] = JsonObject(it) }
        }
    }
    return JsonObject(out)
}

/** One account's documents as last seen, answers of the server worth having offline, and the changes still to send. */
class Mirror(private val dir: File) {
    private val dataFile = File(dir, "documents.json")
    private val changesFile = File(dir, "changes.json")
    private val answers = File(dir, "answers")

    @Volatile
    var data: MirrorData = runCatching { AppJson.decodeFromString(MirrorData.serializer(), dataFile.readText()) }.getOrDefault(MirrorData())
        private set
    private var dirty = false

    private val _changes = MutableStateFlow(loadChanges())
    val changes: StateFlow<List<Change>> = _changes.asStateFlow()

    private fun loadChanges(): List<Change> {
        if (!changesFile.exists()) return emptyList()
        return runCatching { AppJson.decodeFromString(ListSerializer(Change.serializer()), changesFile.readText()) }.getOrElse {
            // Never overwrite what can't be read: put it aside.
            changesFile.renameTo(File(dir, "changes-unreadable-${System.currentTimeMillis()}.json"))
            emptyList()
        }
    }

    val empty get() = data.docs.isEmpty() && data.fullAt.isEmpty()

    @Synchronized
    private fun set(d: MirrorData) {
        if (d == data) return
        data = d
        dirty = true
    }

    /** Written now and then, not on every answer: it can always be fetched again. */
    @Synchronized
    fun save() {
        if (!dirty) return
        runCatching { writeSafely(dataFile, AppJson.encodeToString(MirrorData.serializer(), data)) }.onSuccess { dirty = false }
    }

    @Synchronized
    fun learn(docs: List<Document>) = set(data.copy(docs = data.docs + docs.map { it.copy(snippet = emptyList(), matchedPage = null) }.associateBy { it.id }))

    @Synchronized
    fun forget(id: String) = set(data.copy(docs = data.docs - id))

    /** The whole list was gone through: what isn't in it is no longer there. */
    @Synchronized
    fun replaceAll(docs: List<Document>, at: String) = set(data.copy(docs = docs.associateBy { it.id }, fullAt = at))

    @Synchronized
    fun learnNames(kind: String, items: List<Taxonomy>) = set(data.copy(names = data.names + (kind to items)))

    /* ------------------------------------------------------------ answers kept as they came */

    private fun answerFile(key: String) = File(answers, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) } + ".json")

    fun keep(key: String, body: String) {
        if (body.length > 2_000_000) return
        runCatching { answers.mkdirs(); writeSafely(answerFile(key), body); if (Math.random() < 0.02) trimCache(answers, ANSWERS_BYTES) }
    }

    fun kept(key: String): String? = runCatching { answerFile(key).takeIf { it.exists() }?.readText() }.getOrNull()

    /* ------------------------------------------------------------ changes to send */

    @Synchronized
    private fun put(l: List<Change>) {
        // On disk first: a change the screen shows as made must survive the app being stopped.
        writeSafely(changesFile, AppJson.encodeToString(ListSerializer(Change.serializer()), l))
        _changes.value = l
    }

    @Synchronized
    fun queue(c: Change) = put(_changes.value + c)

    @Synchronized
    fun done(id: String) = put(_changes.value.filterNot { it.id == id })

    @Synchronized
    fun update(id: String, f: (Change) -> Change) = put(_changes.value.map { if (it.id == id) f(it) else it })

    fun hasChanges(docId: String) = _changes.value.any { it.docId == docId }

    private fun find(kind: String, id: String): Ref? = data.names[kind]?.firstOrNull { it.id == id }?.let { Ref(it.id, it.name, it.color) }
        ?: madeUp[id]

    /** Names typed offline get an id for the time being; what is sent is the name. */
    private val madeUp = HashMap<String, Ref>()

    fun named(kind: String, name: String, spaceId: String?): Ref {
        val n = name.trim()
        val all = data.names[kind].orEmpty().filter { it.name.equals(n, ignoreCase = true) }
        (all.firstOrNull { it.spaceId == spaceId } ?: all.firstOrNull())?.let { return Ref(it.id, it.name, it.color) }
        val id = LOCAL + kind + "-" + UUID.nameUUIDFromBytes(n.lowercase().toByteArray())
        return Ref(id, n).also { synchronized(madeUp) { madeUp[id] = it } }
    }

    fun names(kind: String, spaceId: String?): List<Taxonomy> {
        val known = data.names[kind].orEmpty().filter { spaceId == null || it.spaceId == spaceId }
        val made = synchronized(madeUp) { madeUp.values.filter { it.id.startsWith(LOCAL + kind) } }.filter { m -> known.none { it.name.equals(m.name, true) } }
        return known + made.map { Taxonomy(it.id, spaceId.orEmpty(), it.name) }
    }

    fun ref(kind: String, id: String): Ref? = find(kind, id)

    /** [d] with the changes that haven't been sent yet. */
    fun withChanges(d: Document, list: List<Change> = _changes.value): Document {
        val mine = list.filter { it.docId == d.id }
        if (mine.isEmpty()) return d
        return mine.fold(d) { x, c ->
            when (c.kind) {
                "update" -> runCatching { applyUpdate(x, c.update, ::find) { k, n -> named(k, n, x.space.id) } }.getOrDefault(x)
                "trash" -> x.copy(deletedAt = c.at)
                "restore" -> x.copy(deletedAt = null)
                "note" -> x.copy(noteCount = x.noteCount + 1)
                else -> x
            }
        }.copy(onPhone = if (mine.any { it.error != null }) "problem" else "changed")
    }

    fun document(id: String): Document? = data.docs[id]?.let { withChanges(it) }

    fun documents(): List<Document> {
        val list = _changes.value
        val touched = list.mapTo(HashSet()) { it.docId }
        return data.docs.values.map { if (it.id in touched) withChanges(it, list) else it }
    }

    fun change(d: Document, kind: String, update: JsonObject = JsonObject(emptyMap()), note: String = "") {
        val named = byName(d, update)
        // Nothing to do (a tag that was there already, say).
        if (kind == "update" && named.isEmpty()) return
        // Checked before it's kept: a mistake is said now, not when it's sent.
        if (kind == "update") applyUpdate(d, named, ::find) { k, n -> named(k, n, d.space.id) }
        queue(Change(UUID.randomUUID().toString(), d.id, d.title, kind, named, valuesOf(d, named), note, Instant.now().toString()))
    }

    /** Ids become names: a name made offline has no id on the server yet, and a tag added by somebody else meanwhile must stay. */
    private fun byName(d: Document, u: JsonObject): JsonObject = JsonObject(buildMap {
        for ((k, v) in u) {
            val id = (v as? JsonPrimitive)?.contentOrNull
            fun name(kind: String): JsonElement = if (id == null) JsonNull else JsonPrimitive((find(kind, id) ?: throw ApiException(422, "validation", "That name no longer exists. Choose it again.")).name)
            when (k) {
                "correspondent_id" -> put("correspondent_name", name("correspondents"))
                "document_type_id" -> put("document_type_name", name("document-types"))
                "tag_ids" -> {
                    val want = (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                    val add = want.filter { w -> d.tags.none { it.id == w } }.map { JsonPrimitive((find("tags", it) ?: throw ApiException(422, "validation", "That tag no longer exists. Choose it again.")).name) }
                    val gone = d.tags.filter { it.id !in want }.map { JsonPrimitive(it.name) }
                    if (add.isNotEmpty()) put("add_tag_names", JsonArray(add))
                    if (gone.isNotEmpty()) put("remove_tag_names", JsonArray(gone))
                }
                else -> put(k, v)
            }
        }
    })

    fun delete() {
        dir.deleteRecursively()
    }

    private companion object {
        const val ANSWERS_BYTES = 30L * 1024 * 1024
    }
}
