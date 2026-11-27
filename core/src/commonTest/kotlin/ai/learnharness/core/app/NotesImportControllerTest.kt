package ai.learnharness.core.app

import ai.learnharness.core.agent.subagents.NotesImportInput
import ai.learnharness.core.contracts.EmissionStats
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The notes-import seam. */
class NotesImportControllerTest {
    @Test
    fun aValidImportPassesTrimmedIdentityAndVerbatimText() = runBlocking {
        var seen: NotesImportInput? = null
        val controller = StoreNotesImportController { input ->
            seen = input
            EmissionStats(nodes = 3, chains = 2)
        }
        val result = controller.import(NotesImportRequest("  notes/calculus.md  ", "  text  "))
        assertEquals(NotesImportResult.Imported(EmissionStats(nodes = 3, chains = 2)), result)
        assertEquals("notes/calculus.md", seen!!.filePath)
        assertEquals("  text  ", seen!!.text, "the source text stays verbatim")
    }

    @Test
    fun emptyIdentityOrTextIsRejectedWithoutImporting() = runBlocking {
        var calls = 0
        val controller = StoreNotesImportController {
            calls++
            EmissionStats()
        }
        assertTrue(controller.import(NotesImportRequest("   ", "text")) is NotesImportResult.Failed)
        assertTrue(controller.import(NotesImportRequest("notes.md", "   ")) is NotesImportResult.Failed)
        assertEquals(0, calls)
    }

    @Test
    fun anImportFailureIsReportedHonestly() = runBlocking {
        val controller = StoreNotesImportController { throw IllegalStateException("provider unavailable") }
        val result = controller.import(NotesImportRequest("notes.md", "text"))
        assertTrue(result is NotesImportResult.Failed)
        assertEquals("provider unavailable", result.message)
    }

    @Test
    fun successStatsAreReturnedForTheUi() = runBlocking {
        val controller = StoreNotesImportController { EmissionStats(nodes = 1, chains = 1, droppedChains = 1) }
        val imported = controller.import(NotesImportRequest("a.md", "x")) as NotesImportResult.Imported
        assertEquals(1, imported.stats.nodes)
        assertEquals(1, imported.stats.chains)
        assertEquals(1, imported.stats.droppedChains)
    }
}
