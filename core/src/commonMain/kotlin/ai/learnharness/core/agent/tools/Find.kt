package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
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
 * Pure pi/fd-style search: no shell, no symlink following, mandatory
 * source denials. Restricted default searches share ONE budget/limit across
 * all allowed roots; explicit paths keep their HOME-relative meaning.
 *
 * Port of src/agent/tools/find.ts.
 */
private const val DEFAULT_LIMIT = 1000

private val findInput: JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("pattern") {
            put("type", "string")
            put("minLength", 1)
            put(
                "description",
                "Glob pattern, e.g. '*.ts', '**/*.json', or 'src/**/*.spec.ts'; matched relative to each search root",
            )
        }
        putJsonObject("path") {
            put("type", "string")
            put(
                "description",
                "Directory to search. Default: home when unrestricted, all allowed folders when restricted. " +
                    "Explicit relative paths are home-relative.",
            )
        }
        putJsonObject("limit") {
            put("type", "integer")
            put("description", "Maximum total results across all roots (default: 1000)")
        }
    }
    putJsonArray("required") { add("pattern") }
}

val findTool: AgentTool<Any?> = AgentTool(
    name = "find",
    label = "find",
    description = "Search for files by glob pattern. Returns paths relative to an explicit search directory, or " +
        "absolute paths when searching the allowed folders by default. Use ls without a path to discover allowed " +
        "roots. Ignores node_modules, .git, and Library directories, and skips known sensitive locations " +
        "(including agent transcripts, credential stores and browser profiles), plus .env/.env.* files. Output is " +
        "truncated to $DEFAULT_LIMIT total results or ${formatSize(MAX_OUTPUT_BYTES)} (whichever is hit first).",
    parameters = findInput,
    execute = serverExecute("find") { input, ctx ->
        if (ctx.cancelled()) return@serverExecute "Operation aborted"
        val policy = resolvePolicy()
        val search = sourceSearchRoots(input.str("path"), policy)
        for (root in search.roots) {
            val statResult = try {
                Files.current.stat(root)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val stat = statResult ?: throw IllegalStateException("Path not found: $root")
            if (!stat.isDirectory) throw IllegalStateException("Not a directory: $root")
        }
        val pattern = input.str("pattern") ?: ""
        val effectiveLimit = input.long("limit")?.toIntClamped() ?: DEFAULT_LIMIT
        val matches = mutableListOf<String>()
        val deadline = epochMillis() + WALK_TIMEOUT_MS
        var limitReached = false
        var timedOut = false
        var aborted = false
        for (root in search.roots) {
            val result = walkFiles(
                root,
                visit = { filePath ->
                    val rel = PathOps.relative(root, filePath).split(PathOps.sep).joinToString("/")
                    if (!matchGlob(rel, pattern)) {
                        false
                    } else if (matches.size >= effectiveLimit) {
                        limitReached = true
                        true
                    } else {
                        matches.add(if (search.multiRoot) filePath else rel)
                        false
                    }
                },
                cancelled = { ctx.cancelled() },
                options = WalkOptions(policy = policy, deadline = deadline),
            )
            timedOut = timedOut || result.timedOut
            aborted = aborted || result.aborted
            if (timedOut || aborted || limitReached) break
        }
        val notices = search.notices.toMutableList()
        val finish: (String) -> String = { body ->
            if (notices.isNotEmpty()) "$body\n\n[${notices.joinToString(". ")}]" else body
        }
        if (aborted) {
            return@serverExecute finish(
                if (matches.isNotEmpty()) {
                    "${capOutput(matches).content}\n\n[search aborted — partial results]"
                } else {
                    "Search aborted before any results."
                },
            )
        }
        if (matches.isEmpty() && !limitReached) {
            return@serverExecute finish(
                if (timedOut) {
                    "Search timed out after 10s with no matches yet. Narrow the search to a subdirectory."
                } else {
                    "No files found matching pattern"
                },
            )
        }
        val capped = capOutput(matches)
        if (limitReached || matches.size >= effectiveLimit) {
            notices.add("$effectiveLimit results limit reached")
        }
        if (capped.truncated) notices.add("${formatSize(MAX_OUTPUT_BYTES)} limit reached")
        if (timedOut) notices.add("search timed out after 10s — partial results, narrow the directory")
        finish(capped.content)
    },
)
