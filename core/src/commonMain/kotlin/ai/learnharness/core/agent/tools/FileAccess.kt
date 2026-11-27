package ai.learnharness.core.agent.tools

import kotlinx.coroutines.CancellationException

/**
 * Learner-source policy seam, based on lickbot's #157. The server supplies
 * current preferences per operation; agents never import the settings store.
 * Mandatory sensitive/credential denials remain in fs-shared, independently
 * of this OPTIONAL boundary. Empty is closed only when restricted is true.
 *
 * Port of src/agent/tools/file-access.ts. The composition root installs the
 * settings-backed provider via [setFileAccessPolicy] (the fileAccess section
 * of the user settings record, ai.learnharness.core.settings).
 */
data class FileAccessPolicy(
    val restricted: Boolean,
    val folders: List<String>,
    val error: String? = null,
)

data class ResolvedFileAccessPolicy(
    val restricted: Boolean,
    val folders: List<String>,
    val unavailable: List<String>,
)

private val OPEN_POLICY = FileAccessPolicy(restricted = false, folders = emptyList())

private var currentPolicy: () -> FileAccessPolicy = { OPEN_POLICY }

fun setFileAccessPolicy(provider: () -> FileAccessPolicy) {
    currentPolicy = provider
}

fun fileAccessPolicy(): FileAccessPolicy {
    val policy = try {
        currentPolicy()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw IllegalStateException(
            "File-access configuration error: preferences cannot be read. Repair File access in Settings → Agent → Tools.",
        )
    }
    policy.error?.let { throw IllegalStateException(it) }
    // Kotlin's types already rule out non-boolean `restricted` / non-array
    // `folders` / non-string entries; the absolute-path + NUL checks remain.
    if (policy.folders.any { !PathOps.isAbsolute(it) || it.contains("\u0000") }) {
        throw IllegalStateException(
            "File-access configuration error: invalid policy. Repair File access in Settings → Agent → Tools.",
        )
    }
    return policy
}

/**
 * Comparison only: preserve the accepted #421 Windows namespace/ADS
 * semantics. The returned spelling is never used for opening a file.
 */
fun comparisonPath(absolute: String): String {
    var normalized = PathOps.resolve(absolute)
    if (PathOps.windows) {
        if (normalized.startsWith("\\\\?\\UNC\\")) {
            normalized = "\\\\${normalized.substring(8)}"
        } else if (normalized.startsWith("\\\\?\\")) {
            normalized = normalized.substring(4)
        }
        val base = PathOps.basename(normalized)
        val stream = base.indexOf(':')
        if (stream != -1) normalized = PathOps.join(PathOps.dirname(normalized), base.substring(0, stream))
    }
    return normalized
}

/**
 * Segment-aware containment; ignoreCase is ONLY for the existing home
 * denylist. Do not globally casefold configured allowed folders.
 */
fun isWithin(absolute: String, root: String, ignoreCase: Boolean = false): Boolean {
    var child = comparisonPath(absolute)
    var parent = comparisonPath(root)
    if (ignoreCase) {
        child = child.lowercase()
        parent = parent.lowercase()
    }
    val rel = PathOps.relative(parent, child)
    return rel == "" || (rel != ".." && !rel.startsWith("..${PathOps.sep}") && !PathOps.isAbsolute(rel))
}

/**
 * The accepted strict canonical resolver, including missing descendants.
 * Loops/permissions must not turn a source into an unchecked lexical path.
 *
 * RECONCILE: suspends because the platform realpath is async (the seam).
 */
suspend fun realSourcePath(absolute: String): String {
    try {
        return Files.current.realPath(absolute)
    } catch (e: FsPathMissingException) {
        val parent = PathOps.dirname(absolute)
        return if (parent == absolute) absolute else PathOps.join(realSourcePath(parent), PathOps.basename(absolute))
    }
}

/**
 * One snapshot per tool call, shared by every root in a multi-root search.
 * Unmounted/unreadable roots never become a default-home fallback.
 */
suspend fun resolvePolicy(policy: FileAccessPolicy? = null): ResolvedFileAccessPolicy {
    val effective = policy ?: fileAccessPolicy()
    effective.error?.let { throw IllegalStateException(it) }
    if (!effective.restricted) {
        return ResolvedFileAccessPolicy(restricted = false, folders = emptyList(), unavailable = emptyList())
    }
    val folders = mutableListOf<String>()
    val unavailable = mutableListOf<String>()
    for (folder in effective.folders) {
        try {
            val real = Files.current.realPath(folder)
            if (!Files.current.isDirectory(real)) throw IllegalStateException("not a directory")
            // fs.accessSync(real, R_OK | X_OK): the seam has no permission
            // probe; listing a directory requires read+traverse permission on
            // every target platform. VERIFY: platform access check.
            Files.current.list(real)
            if (!folders.any { isWithin(real, it) }) {
                for (i in folders.size - 1 downTo 0) {
                    if (isWithin(folders[i], real)) folders.removeAt(i)
                }
                folders.add(real)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unavailable.add("Unavailable allowed folder: $folder")
        }
    }
    return ResolvedFileAccessPolicy(restricted = true, folders = folders, unavailable = unavailable)
}

/**
 * Accept only canonical source locations contained by the snapshot. Source
 * symlinks resolve before containment; a link cannot escape the chosen roots.
 * fs-shared runs its mandatory named AND canonical denials before this gate.
 */
suspend fun guardSourcePath(
    absolute: String,
    policy: ResolvedFileAccessPolicy? = null,
): String {
    val effective = policy ?: resolvePolicy()
    val real = realSourcePath(absolute)
    if (effective.restricted && effective.folders.none { isWithin(real, it) }) {
        throw IllegalStateException(
            "Access denied: $absolute is outside the allowed folders, or no allowed folders are available. " +
                "Use ls without a path to list allowed folders, or ask the learner to adjust File access in Settings → Agent → Tools.",
        )
    }
    return real
}
