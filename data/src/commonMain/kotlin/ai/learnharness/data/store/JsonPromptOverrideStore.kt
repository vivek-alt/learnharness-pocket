package ai.learnharness.data.store

import ai.learnharness.core.ports.PromptOverrideStore
import ai.learnharness.core.prompt.isValidSegmentPath
import ai.learnharness.data.filestore.FileStore
import ai.learnharness.data.filestore.joinPosix

/**
 * Per-segment system-prompt override files under `prompts/`, mirroring the
 * source layout ("system-prompt.md", "teacher/20-teaching.md", ...).
 *
 * Path discipline is core's [isValidSegmentPath] grammar: only `.md` under
 * the known agent folders, no traversal. Invalid paths are a silent no-op /
 * null, exactly like the reference adapter. File presence is NOT the
 * override — the settings record's agent.prompts switch remains the on/off.
 */
class JsonPromptOverrideStore(
    private val files: FileStore,
    private val dir: String = "prompts",
) : PromptOverrideStore {

    override fun listOverrides(): List<String> =
        files.listFilesRecursive(dir)
            .filter { it.endsWith(".md") && isValidSegmentPath(it) }
            .sorted()

    override fun readOverride(segmentPath: String): String? {
        if (!isValidSegmentPath(segmentPath)) return null
        return files.readText(joinPosix(dir, segmentPath))
    }

    override fun writeOverride(segmentPath: String, text: String) {
        if (!isValidSegmentPath(segmentPath)) return
        files.writeText(joinPosix(dir, segmentPath), text)
    }

    override fun deleteOverride(segmentPath: String) {
        if (!isValidSegmentPath(segmentPath)) return
        files.delete(joinPosix(dir, segmentPath))
    }
}
