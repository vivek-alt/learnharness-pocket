package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.serial.long
import ai.learnharness.core.serial.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The ls tool — sources v1 (2026-09-19): a port of pi's
 * dist/core/tools/ls.js, home-anchored (FsShared.kt). Schemas and the
 * output format are pi-verbatim; the only semantic deltas: the default
 * directory is the learner's home, and the path description says so.
 * Read-only by construction — readdir/stat only, no mutation APIs.
 */

private const val DEFAULT_LIMIT = 500

private val lsInput: JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("path") {
            put("type", "string")
            put(
                "description",
                "Directory to list. Default: home when unrestricted, the allowed folder paths when restricted. " +
                    "Explicit relative paths are home-relative.",
            )
        }
        putJsonObject("limit") {
            put("type", "integer")
            put("description", "Maximum number of entries to return (default: 500)")
        }
    }
}

val lsTool: AgentTool<Any?> = AgentTool(
    name = "ls",
    label = "ls",
    description = "List directory contents, or list the allowed folder paths when restriction is enabled and no " +
        "path is supplied. Inspect a listed folder by supplying its path. Returns entries sorted alphabetically, " +
        "with '/' suffix for directories. Includes dotfiles. Output is truncated to $DEFAULT_LIMIT entries or " +
        "${formatSize(MAX_OUTPUT_BYTES)} (whichever is hit first).",
    parameters = lsInput,
    execute = serverExecute("ls") { input, _ ->
        val policy = resolvePolicy()
        val rawPath = input.str("path")
        val requestedLimit = input.long("limit")?.toIntClamped()
        if (rawPath.isNullOrEmpty() && policy.restricted) {
            val search = sourceSearchRoots(null, policy)
            val limit = maxOf(0, requestedLimit ?: DEFAULT_LIMIT)
            val capped = capOutput(listOf("Allowed folders:") + search.roots.take(limit))
            val notices = search.notices.toMutableList()
            if (search.roots.size > limit) notices.add("$limit entries limit")
            if (capped.truncated) notices.add("${formatSize(MAX_OUTPUT_BYTES)} limit")
            return@serverExecute if (notices.isNotEmpty()) {
                "${capped.content}\n\n[${notices.joinToString(". ")}]"
            } else {
                capped.content
            }
        }
        val dirPath = resolveSourcePath(rawPath, policy)

        val statResult = try {
            Files.current.stat(dirPath)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val stat = statResult ?: throw IllegalStateException("Path not found: $dirPath")
        if (!stat.isDirectory) throw IllegalStateException("Not a directory: $dirPath")

        val entries = try {
            Files.current.list(dirPath).map { it.name }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("Cannot read directory: ${e.message}")
        }

        // pi: alphabetical, case-insensitive.
        // RECONCILE: no Collator in commonMain — natural (code-point) order on
        // the lowercased names, stable like Array.prototype.sort.
        val sorted = entries.sortedWith(compareBy { it.lowercase() })

        val effectiveLimit = requestedLimit ?: DEFAULT_LIMIT
        val lines = mutableListOf<String>()
        var entryLimitReached = false
        for (entry in sorted) {
            if (lines.size >= effectiveLimit) {
                entryLimitReached = true
                break
            }
            val entryStat = try {
                val fullPath = if (policy.restricted) {
                    resolveSourcePath(PathOps.join(dirPath, entry), policy)
                } else {
                    PathOps.join(dirPath, entry)
                }
                Files.current.stat(fullPath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // pi: skip entries it cannot stat
                null
            }
            if (entryStat != null) {
                lines.add(if (entryStat.isDirectory) "$entry/" else entry)
            }
        }

        val capped = capOutput(lines)
        if (lines.isEmpty()) return@serverExecute "Directory is empty"
        val notices = mutableListOf<String>()
        if (entryLimitReached) notices.add("$effectiveLimit entries limit")
        if (capped.truncated) notices.add("${formatSize(MAX_OUTPUT_BYTES)} limit")
        if (notices.isNotEmpty()) "${capped.content}\n\n[Truncated: ${notices.joinToString(", ")}]" else capped.content
    },
)
