package ai.learnharness.core.app

import ai.learnharness.core.agent.subagents.NotesImportError
import ai.learnharness.core.agent.subagents.NotesImportInput
import ai.learnharness.core.contracts.EmissionStats

/** One user-pasted notes source. */
data class NotesImportRequest(
    /** The source's identity/label (a file path or a chosen title). */
    val filePath: String,
    /** The notes, verbatim. */
    val text: String,
)

sealed interface NotesImportResult {
    data class Imported(val stats: EmissionStats) : NotesImportResult
    data class Failed(val message: String, val partialStats: EmissionStats? = null) : NotesImportResult
}

/** The notes-import seam (text; PDF extraction is a platform pre-step). */
interface NotesImportController {
    suspend fun import(request: NotesImportRequest): NotesImportResult
}

class StoreNotesImportController(
    private val importer: suspend (NotesImportInput) -> EmissionStats,
) : NotesImportController {
    override suspend fun import(request: NotesImportRequest): NotesImportResult {
        val path = request.filePath.trim()
        val text = request.text.trim()
        if (path.isEmpty()) return NotesImportResult.Failed("Enter a source name or path.")
        if (text.isEmpty()) return NotesImportResult.Failed("Paste some notes first.")
        return try {
            NotesImportResult.Imported(importer(NotesImportInput(filePath = path, text = request.text)))
        } catch (error: NotesImportError) {
            NotesImportResult.Failed(
                error.message ?: "Notes import did not finish.",
                partialStats = error.partialStats,
            )
        } catch (error: Exception) {
            NotesImportResult.Failed(error.message ?: "Notes import failed.")
        }
    }
}
