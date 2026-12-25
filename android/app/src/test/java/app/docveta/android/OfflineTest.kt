package app.docveta.android

import app.docveta.android.data.ApiClient
import app.docveta.android.data.ApiException
import app.docveta.android.data.AppJson
import app.docveta.android.data.DocQuery
import app.docveta.android.data.Document
import app.docveta.android.data.LOCAL
import app.docveta.android.data.Library
import app.docveta.android.data.LocalDoc
import app.docveta.android.data.MemoryStore
import app.docveta.android.data.PHONE_SPACE
import app.docveta.android.data.PageText
import app.docveta.android.data.PhoneSide
import app.docveta.android.data.Ref
import app.docveta.android.data.Repository
import app.docveta.android.data.Searchable
import app.docveta.android.data.SendTo
import app.docveta.android.data.SessionStore
import app.docveta.android.data.bulk
import app.docveta.android.data.pages
import app.docveta.android.data.searchLocally
import app.docveta.android.data.updateProfile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private fun add(l: Library, name: String = "bill.pdf", title: String? = null, body: String = "file", sendTo: SendTo? = null) =
    l.add(name, Library.mimeOf(name), title, null, "scan", sendTo) { f, _ -> f.writeText(body) }

/** The library is the only copy of what's in it: nothing may get lost there. */
class LibraryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val root get() = File(tmp.root, "library")

    @Test
    fun isThereAgainAfterARestart() {
        val a = Library(root)
        val d = add(a, title = "Water bill")
        a.setText(d.doc.id, listOf(PageText("Meter 1234", 1)))
        a.change(d.doc.id, edit = true) { it.copy(doc = it.doc.copy(tags = listOf(a.named("tags", "Home")))) }
        val b = Library(root)
        val got = b.get(d.doc.id)!!
        assertEquals("Water bill", got.doc.title)
        assertEquals("Home", got.doc.tags.single().name)
        assertEquals("file", b.file(got).readText())
        assertEquals("Meter 1234", b.text(d.doc.id).single().text)
    }

    @Test
    fun aFailedCopyAddsNothing() {
        val l = Library(root)
        try {
            l.add("x.pdf", "application/pdf", null, null, "web", null) { f, _ -> f.writeText("half"); throw java.io.IOException("No space left on device") }
            fail("should have thrown")
        } catch (e: java.io.IOException) {
            assertTrue(l.all().isEmpty())
        }
        assertTrue(Library(root).all().isEmpty())
    }

    @Test
    fun unreadableDetailsDoNotLoseTheFile() {
        val d = add(Library(root), "contract.pdf", body = "important")
        File(root, "${d.doc.id}/doc.json").writeText("{ half a fi")
        val l = Library(root)
        val got = l.get(d.doc.id)!!
        assertEquals("contract", got.doc.title)
        assertEquals("important", l.file(got).readText())
    }

    @Test
    fun staysWhenItWasEditedWhileBeingSent() {
        val l = Library(root)
        val d = add(l)
        val sent = d.doc.version
        l.change(d.doc.id, edit = true) { it.copy(doc = it.doc.copy(title = "Renamed meanwhile")) }
        assertFalse(l.finish(d.doc.id, sent, "server-1"))
        assertNotNull(l.get(d.doc.id))
        assertTrue(l.finish(d.doc.id, l.get(d.doc.id)!!.doc.version, "server-1"))
        assertNull(l.get(d.doc.id))
        assertEquals("server-1", Library(root).movedTo(d.doc.id))
    }

    @Test
    fun aCopyBringsEverythingBack() {
        val l = Library(root)
        val d = add(l, "p.pdf", "Pass/port: 2026", "scan", SendTo("https://a|u", "s"))
        l.setText(d.doc.id, listOf(PageText("Republic", 1)))
        val zip = ByteArrayOutputStream().also { l.export(it) }.toByteArray()
        assertEquals(0 to 1, l.import(ByteArrayInputStream(zip))) // still here: left alone
        val other = Library(File(tmp.root, "other"))
        assertEquals(1 to 0, other.import(ByteArrayInputStream(zip)))
        val got = other.get(d.doc.id)!!
        assertEquals("Pass/port: 2026", got.doc.title)
        assertEquals("scan", other.file(got).readText())
        assertEquals("Republic", other.text(d.doc.id).single().text)
        assertNull(got.sendTo)
        assertEquals(1, Library(File(tmp.root, "other")).all().size)
    }

    @Test
    fun anotherZipIsRefusedAndCannotWriteOutside() {
        val bytes = ByteArrayOutputStream().also { o -> java.util.zip.ZipOutputStream(o).use { z -> for (n in listOf("../evil.txt", "a/../../evil.txt", "x/y/z.txt", "doc/readme.txt")) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(1); z.closeEntry() } } }.toByteArray()
        val l = Library(root)
        try {
            l.import(ByteArrayInputStream(bytes))
            fail("should have been refused")
        } catch (e: ApiException) {
            assertEquals("not_a_copy", e.code)
        }
        assertFalse(File(tmp.root, "evil.txt").exists())
        assertFalse(File(tmp.root.parentFile, "evil.txt").exists())
    }
}

class LocalSearchTest {
    private fun doc(id: String, title: String, date: String? = null, tag: String? = null, added: String = "2026-12-0$id") =
        Document(id = id, space = Ref("s", "S"), title = title, documentDate = date, addedAt = added, tags = listOfNotNull(tag?.let { Ref("t-$it", it) }), correspondent = if (id == "1") Ref("c", "State Bank") else null)

    private val all = listOf(
        Searchable(doc("1", "Statement", "2026-03-31", "Tax"), "Closing balance 12,400"),
        Searchable(doc("2", "Water bill", "2025-07-01", "Home"), "Amount due on Friday"),
        Searchable(doc("3", "Passport"), "Republic of India"),
        Searchable(doc("4", "Old bill").copy(deletedAt = "2026-12-05"), ""),
    )

    private fun find(q: String, vararg more: Pair<String, String>) = searchLocally(all, mapOf("q" to q) + more, emptyList(), LocalDate.parse("2026-12-10")).items.map { it.id }

    @Test
    fun understandsTheSearchTips() {
        assertEquals(listOf("3", "2", "1"), find(""))
        assertEquals(listOf("2"), find("bill"))
        assertEquals(listOf("4"), find("bill", "trash" to "true"))
        assertEquals(listOf("1"), find("tag:tax"))
        assertEquals(listOf("1"), find("from:\"State Bank\""))
        assertEquals(listOf("3", "2"), find("-tag:tax"))
        assertEquals(listOf("1"), find("date:2026-01..2026-06"))
        assertEquals(listOf("2"), find("date:2025"))
        assertEquals(listOf("3"), find("added:7d"))
        assertEquals(listOf("3"), find("untagged"))
        assertEquals(listOf("2"), find("\"due on\""))
        assertEquals(emptyList<String>(), find("bill balance"))
    }

    @Test
    fun showsWhereTheWordIs() {
        val s = searchLocally(all, mapOf("q" to "balance"), emptyList()).items.single().snippet
        assertEquals("balance", s.single { it.hit }.text)
        assertEquals("Closing balance 12,400", s.joinToString("") { it.text })
    }

    @Test
    fun pages() {
        val first = searchLocally(all, mapOf("limit" to "2"), emptyList())
        assertEquals(3, first.total)
        assertEquals(listOf("1"), searchLocally(all, mapOf("limit" to "2", "cursor" to first.nextCursor), emptyList()).items.map { it.id })
    }
}

/** Without a server the screens ask the same questions; the phone answers them. */
class WithoutServerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val session = SessionStore(MemoryStore()).apply { localOnly = true }
    private lateinit var library: Library
    private lateinit var repo: Repository

    @Before
    fun up() {
        library = Library(File(tmp.root, "library"))
        val api = ApiClient(session).also { it.phone = PhoneSide(session, library, File(tmp.root, "accounts")) }
        repo = Repository(api, session, File(tmp.root, "cache"))
    }

    @Test
    fun filesDocumentsLikeWithOne() = runBlocking {
        assertEquals(listOf(PHONE_SPACE), repo.me().spaces.map { it.id })
        val id = add(library, title = "Bill").doc.id
        library.setText(id, listOf(PageText("Kilowatt hours", 1)))
        val tag = repo.createTaxonomy("tags", PHONE_SPACE, "Home")
        repo.setTags(id, listOf(tag.id), 1)
        repo.setCorrespondent(id, repo.createTaxonomy("correspondents", PHONE_SPACE, "BESCOM").id, null)
        repo.setDate(id, "2026-07-01", null)
        repo.addNote(id, "Paid in cash")
        repo.markReviewed(id)
        val d = repo.documents(DocQuery(q = "kilowatt tag:home from:bescom")).items.single()
        assertEquals("2026-07-01", d.documentDate)
        assertEquals(1, d.noteCount)
        assertFalse(d.inbox)
        assertEquals("Kilowatt hours", repo.pages(id).single().text)
        assertEquals(1, repo.taxonomy("tags", null).single { it.name == "Home" }.documentCount)
        assertEquals(1, repo.documents(DocQuery(tagIds = listOf(tag.id))).total)

        assertEquals(1, repo.bulk(listOf(id), "update", buildJsonObject { put("add_tag_names", JsonArray(listOf(JsonPrimitive("Power")))) }).succeeded)
        assertEquals(listOf("Home", "Power"), repo.document(id).tags.map { it.name })

        repo.trash(id)
        assertEquals(0, repo.documents(DocQuery()).total)
        assertEquals(1, repo.stats().trash)
        repo.restore(id)
        assertEquals(1, repo.documents(DocQuery()).total)
        repo.deleteForever(id)
        assertTrue(library.all().isEmpty())
    }

    @Test
    fun saysWhatNeedsAServerAndWhatIsWrong() = runBlocking {
        val id = add(library).doc.id
        try { repo.createShare(id, 7, null, true); fail() } catch (e: ApiException) { assertEquals("needs_server", e.code) }
        try { repo.setTitle(id, " ", null); fail() } catch (e: ApiException) { assertEquals("Enter a title", e.message) }
        assertEquals("bill", repo.document(id).title)
    }

    @Test
    fun keepsTheProfile() = runBlocking {
        repo.updateProfile(buildJsonObject { put("display_name", "Asha"); put("date_format", "YYYY-MM-DD") })
        assertEquals("Asha", repo.me().displayName)
        assertEquals("YYYY-MM-DD", repo.cachedMe()!!.dateFormat)
    }
}

/** A small stand-in for the server, with one document, that can be switched off. */
class OfflineTest {
    @get:Rule val tmp = TemporaryFolder()
    private val session = SessionStore(MemoryStore())
    private lateinit var server: MockWebServer
    private lateinit var library: Library
    private lateinit var phone: PhoneSide
    private lateinit var api: ApiClient
    private lateinit var repo: Repository

    @Volatile private var down = false
    @Volatile private var loseAnswerTo: String? = null
    private var title = "Bill"
    private var tags = listOf("Home")
    private var date: String? = null
    private var version = 1
    private var trashed = false
    private val notes = mutableListOf<Pair<String, String>>()
    private val asked = mutableListOf<String>()

    private fun doc() = """{"id":"d1","space":{"id":"s1","name":"Family"},"title":"$title","document_date":${date?.let { "\"$it\"" }},"version":$version,"inbox":true,"status":"ready","updated_at":"v$version",""" +
        """"deleted_at":${if (trashed) "\"2026-12-25T00:00:00Z\"" else null},"added_at":"2026-12-01T00:00:00Z","tags":[${tags.joinToString(",") { """{"id":"t-$it","name":"$it"}""" }}]}"""

    private fun answer(r: RecordedRequest): MockResponse {
        val path = r.requestUrl!!.encodedPath.removePrefix("/api/v1")
        val body = r.body.readUtf8()
        asked += "${r.method} $path"
        fun ok(s: String) = MockResponse().setBody(s)
        return when {
            path == "/me" -> ok("""{"id":"u1","email":"a@example.test","display_name":"A","spaces":[{"id":"s1","name":"Family","role":"editor"}]}""")
            path == "/documents/stats" -> ok("""{"total":1,"inbox":1}""")
            path == "/documents" -> ok("""{"items":[${if (trashed == (r.requestUrl!!.queryParameter("trash") == "true")) doc() else ""}],"total":1}""")
            path == "/documents/d1" && r.method == "GET" -> ok(doc())
            path == "/documents/d1" && r.method == "DELETE" -> { trashed = true; MockResponse().setResponseCode(204) }
            path == "/documents/d1/notes" && r.method == "GET" -> ok("""{"items":[${notes.joinToString(",") { """{"id":"n","body":"${it.first}","created_at":"${it.second}"}""" }}]}""")
            path == "/documents/d1/notes" -> { notes += AppJson.parseToJsonElement(body).jsonObject["body"]!!.jsonPrimitive.content to java.time.Instant.now().toString(); ok("""{"id":"n","body":"x"}""") }
            path == "/documents/bulk" -> {
                val u = AppJson.parseToJsonElement(body).jsonObject["update"]!!.jsonObject
                fun names(k: String) = (u[k] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
                u["title"]?.let { title = it.jsonPrimitive.content }
                u["document_date"]?.let { date = it.jsonPrimitive.content }
                tags = (tags + names("add_tag_names")).distinct() - names("remove_tag_names").toSet()
                version++
                ok("""{"succeeded":1,"failed":[],"remaining":0}""")
            }
            path == "/tags" -> ok("""{"items":[{"id":"t-Home","space_id":"s1","name":"Home"},{"id":"t-Tax","space_id":"s1","name":"Tax"}]}""")
            path == "/correspondents" || path == "/document-types" -> ok("""{"items":[]}""")
            else -> MockResponse().setResponseCode(404).setBody("""{"title":"Not found","code":"not_found"}""")
        }
    }

    @Before
    fun up() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (down) return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                val key = "${request.method} ${request.requestUrl!!.encodedPath.removePrefix("/api/v1")}"
                val a = synchronized(this@OfflineTest) { answer(request) }
                if (key == loseAnswerTo) { loseAnswerTo = null; return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST) }
                return a
            }
        }
        server.start()
        // The address, not "localhost": on Linux that is also ::1, where nothing listens, and after
        // the simulated outage the client (which doesn't retry here) would try that one next.
        session.serverUrl = "http://127.0.0.1:${server.port}"
        session.token = "dvt_x"
        library = Library(File(tmp.root, "library"))
        start()
    }

    /** As after a restart of the app: nothing but what is on disk. */
    private fun start() {
        phone = PhoneSide(session, library, File(tmp.root, "accounts"))
        // Not retried by itself, so that a lost answer stays lost.
        api = ApiClient(session, ApiClient.baseHttp().newBuilder().retryOnConnectionFailure(false).build()).also { it.phone = phone }
        repo = Repository(api, session, File(tmp.root, "cache"))
    }

    private suspend fun online() { down = false; repo.check() }
    private suspend fun seen() { repo.check(); phone.fetchAll { api.direct(it) } }
    private suspend fun send() = phone.sendChanges { api.direct(it) }

    @After
    fun down() = server.shutdown()

    @Test
    fun whatWasSeenCanBeFoundOffline() = runBlocking {
        seen()
        down = true
        start()
        assertEquals("Bill", repo.documents(DocQuery(q = "bill")).items.single().title)
        assertFalse(phone.reachable.value)
        assertEquals("Bill", repo.document("d1").title)
        assertEquals(1, repo.stats().inbox)
        assertEquals("A", repo.me().displayName)
        assertEquals(listOf("Home", "Tax"), repo.taxonomy("tags", "s1").map { it.name })
        try { repo.createShare("d1", 7, null, true); fail() } catch (e: ApiException) { assertTrue(e.isNetwork) }
    }

    @Test
    fun changesMadeOfflineAreSentLater() = runBlocking {
        seen()
        down = true
        repo.setTitle("d1", "Water bill", 1)
        val tag = repo.createTaxonomy("tags", "s1", "Paid")
        repo.setTags("d1", listOf("t-Home", tag.id), 1)
        repo.addNote("d1", "Paid at the counter")
        start() // stopped and started again before the connection was back
        val d = repo.document("d1")
        assertEquals("Water bill", d.title)
        assertEquals(listOf("Home", "Paid"), d.tags.map { it.name })
        assertEquals("changed", d.onPhone)
        assertEquals("Paid at the counter", repo.notes("d1").single().body)
        assertEquals("Bill", title)

        online()
        // Until they are sent, the server's answers must not hide them.
        assertEquals("Water bill", repo.documents(DocQuery()).items.single().title)
        assertTrue(send())
        assertEquals("Water bill", title)
        assertEquals(listOf("Home", "Paid"), tags)
        assertEquals(listOf("Paid at the counter"), notes.map { it.first })
        assertTrue(phone.mirror!!.changes.value.isEmpty())
        assertEquals("", repo.document("d1").onPhone)
    }

    @Test
    fun somebodyElsesChangeToAnotherDetailIsKept() = runBlocking {
        seen()
        down = true
        repo.setTitle("d1", "Mine", 1)
        repo.setTags("d1", listOf("t-Home", "t-Tax"), 1)
        date = "2026-02-02"; tags = listOf("Home", "Urgent"); version = 5
        online()
        assertTrue(send())
        assertEquals("Mine", title)
        assertEquals("2026-02-02", date)
        assertEquals(listOf("Home", "Urgent", "Tax"), tags)
    }

    @Test
    fun theSameDetailWaitsForADecision() = runBlocking {
        seen()
        down = true
        repo.setTitle("d1", "Mine", 1)
        repo.addNote("d1", "after")
        title = "Theirs"; version = 2
        online()
        send()
        val c = phone.mirror!!.changes.value.first()
        assertEquals("Theirs", c.theirs!!["title"]!!.jsonPrimitive.content)
        assertEquals("Theirs", title)
        assertTrue("later changes wait behind it", notes.isEmpty())
        assertEquals("problem", repo.document("d1").onPhone)
        phone.keepMine(c.id)
        assertTrue(send())
        assertEquals("Mine", title)
        assertEquals(1, notes.size)
    }

    @Test
    fun givingUpAChangeShowsTheServersAgain() = runBlocking {
        seen()
        down = true
        repo.setTitle("d1", "Mine", 1)
        title = "Theirs"
        online()
        send()
        phone.dropChange(phone.mirror!!.changes.value.single().id)
        assertEquals("Theirs", repo.document("d1").title)
        assertEquals("Theirs", title)
    }

    @Test
    fun aNoteWhoseAnswerGotLostIsNotSentTwice() = runBlocking {
        seen()
        down = true
        repo.addNote("d1", "Once")
        online()
        loseAnswerTo = "POST /documents/d1/notes"
        assertFalse(send())
        assertEquals(1, phone.mirror!!.changes.value.size)
        online()
        assertTrue(send())
        assertEquals(1, notes.size)
    }

    @Test
    fun aDocumentThatIsGoneIsSaid() = runBlocking {
        seen()
        down = true
        phone.mirror!!.learn(listOf(repo.document("d1").copy(id = "d2")))
        repo.setTitle("d2", "x", 1)
        online()
        send()
        assertEquals("This document is no longer on the server.", phone.mirror!!.changes.value.single().error)
    }

    @Test
    fun anUploadedDocumentIsListedOnceAsRecentlyOpened() {
        session.rememberDoc("d1", "Bill")
        session.rememberDoc("local-1", "Bill")
        session.movedDoc("local-1", "d1")
        assertEquals(listOf("d1" to "Bill"), session.recentDocs)
    }

    @Test
    fun anotherAccountNeitherSeesNorSendsThem() = runBlocking {
        seen()
        down = true
        repo.setTitle("d1", "Private", 1)
        session.account = "elsewhere|u2"
        assertTrue(phone.mirror!!.empty)
        assertTrue(phone.mirror!!.changes.value.isEmpty())
        session.account = "${session.serverUrl}|u1"
        assertEquals(1, phone.mirror!!.changes.value.size)
    }

    @Test
    fun documentsOnThePhoneAreInTheSameList() = runBlocking {
        seen()
        val waiting = add(library, title = "New bill", sendTo = SendTo(session.account!!, "s1", "Family")).doc.id
        add(library, title = "Here only")
        val l = repo.documents(DocQuery())
        assertEquals(3, l.total)
        assertEquals(mapOf("New bill" to "waiting", "Here only" to "only", "Bill" to ""), l.items.associate { it.title to it.onPhone })
        // Changed while it waits: on the phone, not on the server.
        repo.setTitle(waiting, "Newer bill", 1)
        assertTrue(asked.none { LOCAL in it })
        val r = repo.bulk(listOf(waiting, "d1"), "update", buildJsonObject { put("add_tag_names", JsonArray(listOf(JsonPrimitive("Both")))) })
        assertEquals(2, r.succeeded)
        assertEquals("Both", library.get(waiting)!!.doc.tags.single().name)
        assertTrue("Both" in tags)
        // Uploaded: the open screen carries on with the server's document.
        assertTrue(library.finish(waiting, library.get(waiting)!!.doc.version, "d1"))
        assertEquals("d1", repo.document(waiting).id)
    }

    @Test
    fun deletedOnTheServerDisappearsHere() = runBlocking {
        seen()
        phone.mirror!!.learn(listOf(repo.document("d1").copy(id = "old", title = "Deleted elsewhere")))
        phone.mirror!!.replaceAll(phone.mirror!!.data.docs.values.toList(), "2026-01-01T00:00:00Z") // last looked at everything long ago
        phone.fetchAll { api.direct(it) }
        down = true
        assertEquals(listOf("d1"), repo.documents(DocQuery()).items.map { it.id })
    }

    @Test
    fun everythingTypedGoesWithTheFile() {
        val d = LocalDoc(
            Document(id = LOCAL + "1", space = Ref("s1", "Family"), title = "T", documentDate = "2026-01-02", correspondent = Ref("c", "Bank"), documentType = Ref("y", "Letter"),
                tags = listOf(Ref("a", "A"), Ref("b", "B")), language = "hi", physicalLocation = "Shelf", inbox = false), "f.pdf")
        val u: JsonObject = PhoneSide.detailsOf(d)
        assertEquals(setOf("title", "document_date", "correspondent_name", "document_type_name", "add_tag_names", "language", "physical_location", "inbox"), u.keys)
        assertEquals(listOf("A", "B"), u["add_tag_names"]!!.jsonArray.map { it.jsonPrimitive.content })
    }
}
