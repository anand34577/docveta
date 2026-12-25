package app.docveta.android.data

import java.time.LocalDate
import java.time.YearMonth

/*
 * Searching, filtering and sorting documents on the phone, with the same search words as the
 * server (see "Search tips"). For documents kept on this phone, and for all of them while the
 * server can't be reached.
 */

/** A document and the text it is searched by, besides its details. */
class Searchable(val doc: Document, val text: String = "", val notes: String = "")

private class Term(val not: Boolean, val key: String, val value: String)

private val termRe = Regex("""(-)?(?:(tag|from|type|date|added|is):)?("[^"]*"|\S+)""", RegexOption.IGNORE_CASE)

private fun parse(q: String): List<Term> = termRe.findAll(q.trim()).mapNotNull { m ->
    val value = m.groupValues[3].trim('"').trim().lowercase()
    if (value.isEmpty() || value == "-") null else Term(m.groupValues[1] == "-", m.groupValues[2].lowercase(), value)
}.toList()

/** "2026", "2026-03" or "2026-03-15" as its first and last day; null when it's none of them. */
private fun period(s: String): Pair<String, String>? = runCatching {
    when (s.length) {
        4 -> "${s.toInt()}-01-01" to "$s-12-31"
        7 -> YearMonth.parse(s).let { it.atDay(1).toString() to it.atEndOfMonth().toString() }
        else -> LocalDate.parse(s).toString().let { it to it }
    }
}.getOrNull()

private fun since(s: String, today: LocalDate): String? {
    val n = s.dropLast(1).toLongOrNull() ?: return null
    return when (s.last()) {
        'd' -> today.minusDays(n)
        'w' -> today.minusWeeks(n)
        'm' -> today.minusMonths(n)
        'y' -> today.minusYears(n)
        else -> null
    }?.toString()
}

private fun Term.matches(s: Searchable, today: LocalDate): Boolean {
    val d = s.doc
    fun named(r: Ref?) = r?.name?.lowercase()?.contains(value) == true
    val hit = when (key) {
        "tag" -> d.tags.any { named(it) }
        "from" -> named(d.correspondent)
        "type" -> named(d.documentType)
        "is" -> value == "inbox" && d.inbox
        "date" -> {
            val from = period(value.substringBefore(".."))
            val to = period(value.substringAfter(".."))
            val on = d.documentDate?.take(10)
            on != null && from != null && to != null && on >= from.first && on <= to.second
        }
        "added" -> since(value, today).let { it != null && d.addedAt.take(10) >= it }
        else -> if (value == "untagged") d.tags.isEmpty() else {
            sequenceOf(d.title, d.originalFilename, d.correspondent?.name, d.documentType?.name, d.physicalLocation, s.notes, s.text)
                .any { it != null && it.contains(value, ignoreCase = true) } || d.tags.any { named(it) } || d.asn?.toString() == value
        }
    }
    return hit != not
}

/** The words around the first hit in the text, with the hits marked. */
private fun snippet(text: String, words: List<String>): List<Segment> {
    val at = words.mapNotNull { w -> text.indexOf(w, ignoreCase = true).takeIf { it >= 0 } }.minOrNull() ?: return emptyList()
    var from = (at - 50).coerceAtLeast(0)
    if (from > 0) from = text.indexOf(' ', from).takeIf { it in from..at }?.plus(1) ?: from
    val part = text.substring(from, (at + 130).coerceAtMost(text.length)).replace(Regex("\\s+"), " ")
    val out = ArrayList<Segment>()
    var i = 0
    while (i < part.length) {
        val next = words.mapNotNull { w -> part.indexOf(w, i, ignoreCase = true).takeIf { it >= 0 }?.let { it to w.length } }.minByOrNull { it.first }
        if (next == null) break
        if (next.first > i) out += Segment(part.substring(i, next.first))
        out += Segment(part.substring(next.first, next.first + next.second), hit = true)
        i = next.first + next.second
    }
    if (i < part.length) out += Segment(part.substring(i))
    return if (from > 0) listOf(Segment("… ")) + out else out
}

/** Answers what GET /documents would, from [all]. [query] and [multi] are the request's own parameters. */
fun searchLocally(all: List<Searchable>, query: Map<String, String?>, multi: List<Pair<String, String>>, today: LocalDate = LocalDate.now()): DocumentList {
    fun ids(k: String) = multi.filter { it.first == k }.map { it.second }
    val terms = parse(query["q"].orEmpty())
    val words = terms.filter { !it.not && it.key.isEmpty() && it.value != "untagged" }.map { it.value }
    val trash = query["trash"] == "true"
    val status = query["status"]?.split(',')
    val tags = ids("tag_id")
    val senders = ids("correspondent_id")
    val types = ids("document_type_id")
    val found = all.filter { s ->
        val d = s.doc
        (d.deletedAt != null) == trash &&
            (query["space_id"] == null || d.space.id == query["space_id"]) &&
            (query["inbox"] == null || d.inbox == (query["inbox"] == "true")) &&
            (status == null || d.status in status) &&
            (query["untagged"] != "true" || d.tags.isEmpty()) &&
            (query["date_from"] == null || (d.documentDate ?: "") >= query["date_from"]!!) &&
            (query["date_to"] == null || (d.documentDate != null && d.documentDate.take(10) <= query["date_to"]!!)) &&
            tags.all { t -> d.tags.any { it.id == t } } &&
            (senders.isEmpty() || d.correspondent?.id in senders) &&
            (types.isEmpty() || d.documentType?.id in types) &&
            terms.all { it.matches(s, today) }
    }
    val newest = compareByDescending<Searchable> { it.doc.addedAt }.thenByDescending { it.doc.id }
    val order: Comparator<Searchable> = when (query["sort"]) {
        "added" -> newest.reversed()
        "-date" -> compareByDescending<Searchable> { it.doc.documentDate ?: "" }.then(newest)
        "date" -> compareBy<Searchable> { it.doc.documentDate ?: "9999" }.then(newest)
        "title" -> compareBy<Searchable, String>(String.CASE_INSENSITIVE_ORDER) { it.doc.title }.then(newest)
        "-updated" -> compareByDescending<Searchable> { it.doc.updatedAt.ifEmpty { it.doc.addedAt } }.then(newest)
        // Best match: a word in the title counts more than one in the text.
        null -> if (words.isEmpty()) newest else compareByDescending<Searchable> { s -> words.count { s.doc.title.contains(it, ignoreCase = true) } }.then(newest)
        else -> newest
    }
    val from = query["cursor"]?.toIntOrNull() ?: 0
    val limit = query["limit"]?.toIntOrNull() ?: 50
    val page = found.sortedWith(order).drop(from).take(limit)
    return DocumentList(
        items = page.map { s -> if (words.isEmpty()) s.doc else s.doc.copy(snippet = snippet(s.text, words)) },
        total = found.size,
        nextCursor = if (from + page.size < found.size) (from + page.size).toString() else null,
    )
}

/** The counts GET /documents/stats would give. */
fun countLocally(all: List<Document>, weekAgo: String = LocalDate.now().minusDays(7).toString()): Stats {
    val live = all.filter { it.deletedAt == null }
    return Stats(
        total = live.size, inbox = live.count { it.inbox }, processing = live.count { it.status == "processing" }, failed = live.count { it.status == "failed" },
        trash = all.size - live.size, addedThisWeek = live.count { it.addedAt >= weekAgo },
    )
}
