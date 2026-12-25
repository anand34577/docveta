package app.docveta.android.data

/**
 * Sends an edit made on [before]. If the document was changed meanwhile (412), it is sent again
 * on top of the new version, unless that change was to the same detail ([field]): then the
 * refusal is passed on, for the person to decide.
 */
suspend fun savingOver(before: Document, field: (Document) -> Any?, send: suspend (Int) -> Document, reload: suspend () -> Document): Document = try {
    send(before.version)
} catch (e: ApiException) {
    if (e.status != 412) throw e
    val now = reload()
    if (field(now) != field(before)) throw e
    send(now.version)
}
