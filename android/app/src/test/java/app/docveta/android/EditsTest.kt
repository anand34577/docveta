package app.docveta.android

import app.docveta.android.data.ApiException
import app.docveta.android.data.AppJson
import app.docveta.android.data.Document
import app.docveta.android.data.savingOver
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class EditsTest {
    private fun doc(title: String, version: Int): Document =
        AppJson.decodeFromString("""{"id":"d","title":"$title","version":$version,"space":{"id":"s","name":"Family"}}""")

    private fun conflict(): Nothing = throw ApiException(412, "edit_conflict", "changed")

    @Test
    fun anotherDetailChangedMeanwhileDoesNotLoseTheEdit() = runBlocking {
        val sent = mutableListOf<Int>()
        val r = savingOver(doc("Bill", 1), { it.title }, { v -> sent += v; if (v == 1) conflict(); doc("Bill", 3) }, { doc("Bill", 2) })
        assertEquals(listOf(1, 2), sent)
        assertEquals(3, r.version)
    }

    @Test
    fun theSameDetailChangedMeanwhileIsAConflict() = runBlocking {
        try {
            savingOver(doc("Bill", 1), { it.title }, { v -> if (v == 1) conflict(); doc("Mine", 3) }, { doc("Theirs", 2) })
            fail("the other person's title was overwritten")
        } catch (e: ApiException) {
            assertEquals(412, e.status)
        }
    }
}
