package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.long
import ai.learnharness.core.serial.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The grep tool — sources v1 (2026-09-19): pi's dist/core/tools/grep.js
 * ported to a pure scan (pi shells out to rg). Schemas and output
 * formats are pi-verbatim — `relative/path:LINE: text` matches,
 * `relative/path-LINE- text` context lines, the 500-char line cap, the
 * "use read to see full lines" notice. Deltas: home-anchored default,
 * .gitignore replaced by hard noise exclusions, binary detection via NUL
 * sniff, a 2MB file cap, and a wall-clock timeout with partial results.
 * Read-only by construction.
 *
 * Port of src/agent/tools/grep.ts.
 */

private const val DEFAULT_LIMIT = 100
private const val MAX_FILE_BYTES = 2 * 1024 * 1024

private val grepInput: JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("pattern") {
            put("type", "string")
            put("minLength", 1)
            put("description", "Search pattern (regex or literal string)")
        }
        putJsonObject("path") {
            put("type", "string")
            put(
                "description",
                "Directory or file to search. Default: home when unrestricted, all allowed folders when " +
                    "restricted. Explicit relative paths are home-relative.",
            )
        }
        putJsonObject("glob") {
            put("type", "string")
            put("description", "Filter files by glob pattern, e.g. '*.ts' or '**/*.spec.ts'")
        }
        putJsonObject("ignoreCase") {
            put("type", "boolean")
            put("description", "Case-insensitive search (default: false)")
        }
        putJsonObject("literal") {
            put("type", "boolean")
            put("description", "Treat pattern as literal string instead of regex (default: false)")
        }
        putJsonObject("context") {
            put("type", "integer")
            put("minimum", 0)
            put("description", "Number of lines to show before and after each match (default: 0)")
        }
        putJsonObject("limit") {
            put("type", "integer")
            put("minimum", 1)
            put("description", "Maximum number of matches to return (default: 100)")
        }
    }
    putJsonArray("required") { add("pattern") }
}

private val REGEX_SPECIALS = ".*+?^" + '$' + "{}()|[]\\"

/** The reference's `pattern.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")`. */
private fun escapeRegex(text: String): String {
    val out = StringBuilder()
    for (c in text) {
        if (REGEX_SPECIALS.indexOf(c) != -1) out.append('\\')
        out.append(c)
    }
    return out.toString()
}

/** One collected candidate: the file, the root it came from, and whether that root is a directory. */
private data class GrepFile(
    val filePath: String,
    val searchPath: String,
    val isDirectory: Boolean,
)

val grepTool: AgentTool<Any?> = AgentTool(
    name = "grep",
    label = "grep",
    description = "Search file contents for a pattern. Returns matching lines with file paths and line numbers; " +
        "default searches of allowed folders use absolute paths. Use ls without a path to discover allowed roots. " +
        "Ignores node_modules, .git, and Library directories, and skips known sensitive locations (e.g. ~/.ssh, " +
        "~/.aws, ~/.claude, browser profiles and LearnHarness credential stores), plus .env/.env.* files. Output " +
        "is truncated to $DEFAULT_LIMIT matches or ${formatSize(MAX_OUTPUT_BYTES)} (whichever is hit first). Long " +
        "lines are truncated to $GREP_MAX_LINE_LENGTH chars.",
    parameters = grepInput,
    execute = serverExecute("grep") { input, ctx ->
        if (ctx.cancelled()) return@serverExecute "Operation aborted"
        val policy = resolvePolicy()
        val search = sourceSearchRoots(input.str("path"), policy)

        val rawPattern = input.str("pattern") ?: ""
        val regex = Regex(
            if (input.bool("literal") == true) escapeRegex(rawPattern) else rawPattern,
            if (input.bool("ignoreCase") == true) setOf(RegexOption.IGNORE_CASE) else emptySet(),
        )
        val contextValue = input.long("context")?.let {
            if (it > 0) it.toIntClamped() else 0
        } ?: 0
        val effectiveLimit = maxOf(1, input.long("limit")?.toIntClamped() ?: DEFAULT_LIMIT)
        val glob = input.str("glob")?.takeIf { it.isNotEmpty() }

        // One collection budget for the entire union, not 10s per root.
        val files = mutableListOf<GrepFile>()
        val deadline = epochMillis() + WALK_TIMEOUT_MS
        var timedOut = false
        var aborted = false
        for (searchPath in search.roots) {
            val statResult = try {
                Files.current.stat(searchPath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val stat = statResult ?: throw IllegalStateException("Path not found: $searchPath")
            val isDirectory = stat.isDirectory
            if (!isDirectory) {
                files.add(GrepFile(filePath = searchPath, searchPath = searchPath, isDirectory = isDirectory))
            } else {
                val result = walkFiles(
                    searchPath,
                    visit = { filePath ->
                        if (glob != null &&
                            !matchGlob(
                                PathOps.relative(searchPath, filePath).split(PathOps.sep).joinToString("/"),
                                glob,
                            )
                        ) {
                            false
                        } else {
                            files.add(GrepFile(filePath = filePath, searchPath = searchPath, isDirectory = isDirectory))
                            false
                        }
                    },
                    cancelled = { ctx.cancelled() },
                    options = WalkOptions(policy = policy, deadline = deadline),
                )
                timedOut = timedOut || result.timedOut
                aborted = aborted || result.aborted
            }
            if (timedOut || aborted) break
        }

        val outLines = mutableListOf<String>()
        var matchCount = 0
        var limitReached = false
        var linesTruncated = false
        // The scan phase is bounded too (2026-09-19): the walk's 10s deadline
        // bounds COLLECTION, but reading every collected file was unbounded —
        // the grep that outlived its turn by minutes. Same budget, checked per
        // file; abort lands mid-scan with partial results.
        val scanDeadline = epochMillis() + WALK_TIMEOUT_MS
        var scanTimedOut = false

        for (file in files) {
            if (ctx.cancelled()) {
                aborted = true
                break
            }
            if (epochMillis() > scanDeadline) {
                scanTimedOut = true
                break
            }
            if (matchCount >= effectiveLimit) {
                limitReached = true
                break
            }
            val fileStat = try {
                Files.current.stat(file.filePath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: continue
            if (fileStat.size > MAX_FILE_BYTES) continue // rg-style silent skip of huge files
            val binary = try {
                isBinaryFile(file.filePath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                true
            }
            if (binary) continue

            val content = try {
                Files.current.readText(file.filePath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: continue
            val lines = content.replace("\r\n", "\n").replace("\r", "\n").split("\n")
            val rel = if (search.multiRoot) {
                file.filePath
            } else if (file.isDirectory) {
                PathOps.relative(file.searchPath, file.filePath).split(PathOps.sep).joinToString("/")
            } else {
                PathOps.basename(file.filePath)
            }

            for (i in lines.indices) {
                if (regex.containsMatchIn(lines[i])) {
                    if (matchCount >= effectiveLimit) {
                        limitReached = true
                        break
                    }
                    matchCount++
                    val start = if (contextValue > 0) maxOf(1, i + 1 - contextValue) else i + 1
                    val end = if (contextValue > 0) minOf(lines.size, i + 1 + contextValue) else i + 1
                    for (current in start..end) {
                        val truncated = truncateGrepLine(lines.getOrElse(current - 1) { "" })
                        if (truncated.wasTruncated) linesTruncated = true
                        // pi's format: ':' for match lines, '-' for context lines.
                        outLines.add(
                            if (current == i + 1) {
                                "$rel:$current: ${truncated.text}"
                            } else {
                                "$rel-$current- ${truncated.text}"
                            },
                        )
                    }
                }
            }
            if (limitReached) break
        }

        val notices = search.notices.toMutableList()
        val finish: (String) -> String = { body ->
            if (notices.isNotEmpty()) "$body\n\n[${notices.joinToString(". ")}]" else body
        }
        if (aborted) {
            return@serverExecute finish(
                if (outLines.isNotEmpty()) {
                    "${capOutput(outLines).content}\n\n[search aborted — partial results]"
                } else {
                    "Search aborted before any results."
                },
            )
        }
        if (outLines.isEmpty()) {
            return@serverExecute finish(
                if (timedOut || scanTimedOut) {
                    "Search timed out after 10s with no matches yet. Narrow the search to a subdirectory."
                } else {
                    "No matches found"
                },
            )
        }
        val capped = capOutput(outLines)
        if (limitReached || matchCount >= effectiveLimit) {
            notices.add("$effectiveLimit matches limit reached")
        }
        if (linesTruncated) {
            notices.add("Some lines truncated to $GREP_MAX_LINE_LENGTH chars. Use read tool to see full lines")
        }
        if (capped.truncated) notices.add("${formatSize(MAX_OUTPUT_BYTES)} limit reached")
        if (timedOut || scanTimedOut) notices.add("search timed out after 10s — partial results, narrow the directory")
        finish(capped.content)
    },
)
