package ai.learnharness.core.agent.tools

import ai.learnharness.core.serial.epochMillis
import kotlinx.coroutines.CancellationException

/**
 * Shared plumbing for the learner-filesystem tools (ls / find / grep) — port
 * of src/agent/tools/fs-shared.ts. sources v1 (2026-09-19): the agent locates
 * and reads the learner's files itself, so paths need no UI affordance (user
 * decision: no attachments — the learner references files in messages; the
 * agent finds them).
 *
 * Safety posture (user-locked): READ-ONLY by construction — no shell-out,
 * no user-controlled process args, no mutation APIs anywhere here. The one
 * deliberate scope widening vs pi: relative paths and default roots resolve
 * against the LEARNER'S HOME, not a project cwd — the harness has no
 * meaningful working directory, and "find my notes" should just work.
 * The carve-out: sensitive home locations, dotenv files, and the app's
 * configured credential stores are refused by the resolver and skipped by
 * walks — whatever a tool reads is sent to the model provider. This is
 * path-based defense in depth, not a sandbox or content-redaction system.
 *
 * Ported behaviors (mirroring pi's dist/core/tools/{ls,find,grep}.js): the
 * schemas, descriptions, output formats, and truncation notices are copied
 * verbatim except where semantics differ (home default, no .gitignore —
 * replaced by hard noise exclusions).
 */

// ─── The filesystem seam ────────────────────────────────────────────────────
//
// commonMain has no node:fs. The platform layer installs one FileSystem at
// boot (Files.install); every tool goes through Files.current.

/**
 * The learner-filesystem seam. All calls are suspending (the reference's
 * node:fs/promises calls) and all paths are already canonical SOURCE paths
 * unless documented otherwise.
 */
interface FileSystem {
    suspend fun readText(path: String): String
    suspend fun readBytes(path: String): ByteArray

    suspend fun exists(path: String): Boolean
    suspend fun isDirectory(path: String): Boolean

    /** Directory entries (node's readdir withFileTypes): no "." / "..".
     *  Symlinks are NOT followed by the walkers (see [FsEntry]). */
    suspend fun list(path: String): List<FsEntry>

    /** null when the path does not exist. */
    suspend fun stat(path: String): FsStat?

    /**
     * fs.realpathSync.native's strict canonical resolver: the fully resolved
     * real path, no lexical fallback. A missing path (ENOENT/ENOTDIR) throws
     * [FsPathMissingException]; any other platform failure propagates.
     */
    suspend fun realPath(path: String): String
}

data class FsEntry(val name: String, val path: String, val isDirectory: Boolean)
data class FsStat(val size: Long, val isDirectory: Boolean)

/**
 * Thrown by [FileSystem.realPath] for a missing path (node's ENOENT /
 * ENOTDIR). The strict resolver must not turn a loop/permission failure into
 * an unchecked lexical path, so only this "missing" shape is recoverable.
 */
class FsPathMissingException(message: String? = null) : Exception(message)

object Files {
    private var installed: FileSystem? = null

    var current: FileSystem
        get() = installed ?: error("FileSystem not installed")
        set(value) {
            installed = value
        }

    fun install(fs: FileSystem) {
        current = fs
    }
}

/**
 * The two platform path facts fs-shared cannot derive in commonMain:
 * `os.homedir()` (the learner-home anchor) and config.ts's `AUTH_FILE` (the
 * app's credential store: `LH_AUTH_FILE` when set, else `<root>/auth.json`).
 * The composition root installs both; nothing here guesses a home.
 */
object SourcePaths {
    private var homeValue: String? = null
    private var authFileValue: String? = null

    var home: String
        get() = homeValue ?: error("SourcePaths.home not installed")
        set(value) {
            homeValue = value
        }

    var authFile: String
        get() = authFileValue ?: error("SourcePaths.authFile not installed")
        set(value) {
            authFileValue = value
        }

    fun install(home: String, authFile: String) {
        this.home = home
        this.authFile = authFile
    }
}

/**
 * The node:path stand-in. commonMain has no java.nio, so this is a compact
 * POSIX implementation of resolve/join/dirname/basename/relative plus the
 * win32 spellings comparisonPath preserves (separators, drive roots, UNC).
 *
 * RECONCILE: `windows` mirrors `process.platform === "win32"` and is installed
 * by the platform layer (Android is POSIX, so the default is false). `cwd`
 * stands in for node's process cwd when resolve() gets only relative parts.
 */
internal object PathOps {
    var windows: Boolean = false
    var cwd: String = "/"

    val sep: String get() = if (windows) "\\" else "/"

    fun isAbsolute(p: String): Boolean {
        if (!windows) return p.startsWith("/")
        if (p.startsWith("\\\\") || p.startsWith("//")) return true
        if (p.startsWith("\\") || p.startsWith("/")) return true
        return p.length >= 3 && p[1] == ':' && (p[2] == '\\' || p[2] == '/')
    }

    private fun isSep(c: Char): Boolean = c == '/' || (windows && c == '\\')

    /** [prefix, segments]; prefix is "", "/", "\\", "C:", "C:\\" or a UNC root. */
    private fun split(p: String): Pair<String, List<String>> {
        if (!windows) {
            val abs = p.startsWith("/")
            return (if (abs) "/" else "") to p.split("/")
        }
        val s = p.replace('/', '\\')
        if (s.startsWith("\\\\")) {
            val comps = s.substring(2).split("\\")
            val server = comps.getOrNull(0).orEmpty()
            val share = comps.getOrNull(1).orEmpty()
            if (server.isEmpty()) return "\\\\" to emptyList()
            if (share.isEmpty()) return "\\\\$server" to emptyList()
            return "\\\\$server\\$share" to comps.drop(2)
        }
        if (s.length >= 2 && s[1] == ':') {
            val drive = s.substring(0, 2)
            return if (s.length >= 3 && s[2] == '\\') {
                "$drive\\" to s.substring(3).split("\\")
            } else {
                drive to s.substring(2).split("\\")
            }
        }
        if (s.startsWith("\\")) return "\\" to s.substring(1).split("\\")
        return "" to s.split("\\")
    }

    private fun normalize(p: String): String {
        val (prefix, segments) = split(p)
        val rooted = prefix.isNotEmpty()
        val out = mutableListOf<String>()
        for (seg in segments) {
            when (seg) {
                "", "." -> {}
                ".." -> {
                    if (out.isNotEmpty() && out.last() != "..") out.removeAt(out.size - 1)
                    else if (!rooted) out.add("..")
                }
                else -> out.add(seg)
            }
        }
        val body = out.joinToString(sep)
        if (!rooted) return if (body.isEmpty()) "." else body
        return when {
            prefix == "/" -> "/$body"
            prefix == "\\" -> "\\$body"
            prefix.endsWith("\\") -> if (body.isEmpty()) prefix else prefix + body
            prefix.length == 2 && prefix[1] == ':' -> prefix + body // drive-relative "C:a"
            else -> if (body.isEmpty()) prefix else prefix + sep + body
        }
    }

    fun join(vararg parts: String): String {
        val nonEmpty = parts.filter { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) return "."
        return normalize(nonEmpty.joinToString(sep))
    }

    fun resolve(vararg parts: String): String {
        var result = ""
        for (i in parts.indices.reversed()) {
            val p = parts[i]
            if (p.isEmpty()) continue
            result = if (result.isEmpty()) p else p + sep + result
            if (isAbsolute(p)) return normalize(result)
        }
        val base = if (isAbsolute(cwd)) cwd else "/"
        return normalize(if (result.isEmpty()) base else base + sep + result)
    }

    fun dirname(p: String): String = if (windows) dirnameWindows(p) else dirnamePosix(p)

    private fun dirnamePosix(p: String): String {
        if (p.isEmpty()) return "."
        var end = p.length
        while (end > 0 && p[end - 1] == '/') end--
        if (end == 0) return "/"
        var i = end - 1
        while (i >= 0 && p[i] != '/') i--
        if (i < 0) return "."
        var j = i
        while (j > 0 && p[j - 1] == '/') j--
        return if (j == 0) "/" else p.substring(0, j)
    }

    private fun dirnameWindows(p: String): String {
        val s = p.replace('/', '\\')
        if (s.isEmpty()) return "."
        var end = s.length
        while (end > 0 && s[end - 1] == '\\') end--
        if (end == 0) return "\\"
        var i = end - 1
        while (i >= 0 && s[i] != '\\') i--
        if (i < 0) return "."
        var j = i
        while (j > 0 && s[j - 1] == '\\') j--
        if (j == 0) return "\\"
        val head = s.substring(0, j)
        return if (head.length == 2 && head[1] == ':') "$head\\" else head
    }

    fun basename(p: String): String {
        var end = p.length
        while (end > 0 && isSep(p[end - 1])) end--
        if (end == 0) return ""
        var i = end - 1
        while (i >= 0 && !isSep(p[i])) i--
        return p.substring(i + 1, end)
    }

    fun relative(from: String, to: String): String {
        val f = resolve(from)
        val t = resolve(to)
        if (f == t) return ""
        val fromSegs = f.split(sep).filter { it.isNotEmpty() }
        val toSegs = t.split(sep).filter { it.isNotEmpty() }
        // Different win32 drive/UNC roots: node returns the absolute target.
        if (windows && fromSegs.isNotEmpty() && toSegs.isNotEmpty() && fromSegs[0] != toSegs[0]) return t
        var common = 0
        while (common < fromSegs.size && common < toSegs.size && fromSegs[common] == toSegs[common]) common++
        val parts = mutableListOf<String>()
        repeat(fromSegs.size - common) { parts.add("..") }
        for (i in common until toSegs.size) parts.add(toSegs[i])
        return parts.joinToString(sep)
    }
}

// ─── Limits ─────────────────────────────────────────────────────────────────

/** 50KB — pi's DEFAULT_MAX_BYTES, the output ceiling for every fs tool. */
const val MAX_OUTPUT_BYTES: Int = 50 * 1024

/** pi's grep line-truncation length (GREP_MAX_LINE_LENGTH). */
const val GREP_MAX_LINE_LENGTH: Int = 500

/** Wall-clock budget for tree walks (find/grep over a whole home dir). */
const val WALK_TIMEOUT_MS: Long = 10_000L

/**
 * Directory names never entered during walks. node_modules/.git mirror pi's
 * fd/rg defaults; Library/.Trash are the home-root noise the user approved
 * (2026-09-19) — caches, app support, and the trash live under them.
 * Explicit paths (ls/read of ~/Library/…) are NOT filtered — only walks.
 */
private val EXCLUDED_DIR_NAMES = setOf("node_modules", ".git", "Library", ".Trash")

/**
 * Home-relative locations the tools never read or walk into: credential
 * stores, keys, other agents' session transcripts and settings, browser
 * profiles. Unlike EXCLUDED_DIR_NAMES these are refused for explicit paths
 * too (resolveSourcePath), not only skipped by walks. Matched
 * case-insensitively, including on case-sensitive filesystems.
 */
private val SENSITIVE_HOME_PATHS = listOf(
    ".claude",
    ".codex",
    ".cursor",
    ".gemini",
    ".ssh",
    ".gnupg",
    ".aws",
    ".azure",
    ".config/gcloud",
    ".kube",
    ".docker",
    ".netrc",
    ".npmrc",
    ".pypirc",
    ".git-credentials",
    "Library/Keychains",
    "Library/Cookies",
    "Library/Safari",
    "Library/Application Support/Google/Chrome",
    "Library/Application Support/BraveSoftware",
    "Library/Application Support/Microsoft Edge",
    "Library/Application Support/Firefox",
    ".mozilla",
    ".config/google-chrome",
    ".config/chromium",
    ".config/BraveSoftware",
    ".config/microsoft-edge",
    "AppData/Local/Google/Chrome",
    "AppData/Local/BraveSoftware",
    "AppData/Local/Microsoft/Edge",
    "AppData/Roaming/Mozilla",
)

/** Templates are deliberately included: their names do not guarantee safe contents. */
private val ENV_FILE = Regex("""^\.env(\..*)?${'$'}""", RegexOption.IGNORE_CASE)
private val SUBSCRIPTION_FILES = listOf(
    "chatgpt-credentials.json",
    "github-copilot-credentials.json",
    "xai-credentials.json",
)

// Match the actual writers in store/auth.ts and electron/{chatgpt,subscription-store}.cjs.
private val CREDENTIAL_TEMP = Regex(
    """^(?:\.auth\.json\.tmp-\d+|(?:chatgpt|github-copilot|xai)-credentials\.json\.[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\.tmp)${'$'}""",
    RegexOption.IGNORE_CASE,
)
private val ATOMIC_TEMP_UUID = Regex(
    """^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}${'$'}""",
    RegexOption.IGNORE_CASE,
)

private fun credentialFiles(authFile: String = SourcePaths.authFile): List<String> =
    listOf(authFile) + SUBSCRIPTION_FILES.map { PathOps.join(PathOps.dirname(authFile), it) }

private fun isCredentialTemp(absolute: String, directory: String, authBasename: String): Boolean {
    val file = comparisonPath(absolute)
    if (PathOps.relative(comparisonPath(directory), PathOps.dirname(file)) != "") return false
    val name = PathOps.basename(file)
    val prefix = "$authBasename.tmp-"
    return CREDENTIAL_TEMP.matches(name) ||
        (name.lowercase().startsWith(prefix.lowercase()) && ATOMIC_TEMP_UUID.matches(name.substring(prefix.length)))
}

/**
 * String-only check, also usable with synthetic home/credential locations.
 * The runtime guard below additionally resolves both sources and protected
 * roots. Only credentials are app-private denials: learning data remains
 * readable.
 */
fun isSensitivePath(
    absolute: String,
    home: String = SourcePaths.home,
    authFile: String = SourcePaths.authFile,
): Boolean {
    val file = comparisonPath(absolute)
    return ENV_FILE.matches(PathOps.basename(file)) ||
        SENSITIVE_HOME_PATHS.any { isWithin(file, PathOps.join(home, it), true) } ||
        credentialFiles(authFile).any { isWithin(file, it) } ||
        isCredentialTemp(file, PathOps.dirname(authFile), PathOps.basename(comparisonPath(authFile)))
}

/**
 * An unrelated inaccessible/broken protected root must not break ordinary
 * notes. Its named location remains denied; a source's OWN realpath errors
 * still fail closed in checkedSourcePath, never opening its unchecked alias.
 */
private suspend fun protectedRealPath(absolute: String): String =
    try {
        realSourcePath(absolute)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        absolute
    }

/**
 * Expand actual spellings of each protected home location, segment by
 * segment. On a case-sensitive filesystem .ssh and .SSH can BOTH exist
 * and lead to different targets; named and canonical denials must agree.
 * Only list the fixed locations' parent directories, never file contents.
 * The directory-reader argument lets tests model case-sensitive listings
 * on any host, without mounting a volume or touching real private paths.
 */
suspend fun sensitiveHomeLocations(
    home: String,
    readDirectory: (suspend (directory: String) -> List<String>)? = null,
): List<String> {
    val reader: suspend (String) -> List<String> = readDirectory
        ?: { directory -> Files.current.list(directory).map { it.name } }
    val listings = mutableMapOf<String, List<String>>()

    suspend fun entries(directory: String): List<String> {
        listings[directory]?.let { return it }
        val listed = try {
            reader(directory)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        listings[directory] = listed
        return listed
    }

    val locations = mutableListOf<String>()
    for (location in SENSITIVE_HOME_PATHS) {
        var candidates = listOf(home)
        for (segment in location.split("/")) {
            val next = mutableListOf<String>()
            for (parent in candidates) {
                val variants = entries(parent).filter { it.lowercase() == segment.lowercase() }
                val names = if (variants.isNotEmpty()) variants else listOf(segment)
                for (name in names) next.add(PathOps.join(parent, name))
            }
            candidates = next
        }
        locations.addAll(candidates)
    }
    return locations
}

/**
 * One snapshot per resolution/walk, not per visited entry. Resolve protected
 * roots too: a sensitive directory or AUTH_FILE can itself be a symlink to
 * a location outside home. Never read credential contents or app records.
 */
private suspend fun sourcePathCheck(home: String = SourcePaths.home): suspend (String) -> Boolean {
    val homeRoots = sensitiveHomeLocations(home).map { protectedRealPath(it) }
    val files = credentialFiles(SourcePaths.authFile).map { protectedRealPath(it) }
    val credentialDir = protectedRealPath(PathOps.dirname(SourcePaths.authFile))
    return { absolute ->
        isSensitivePath(absolute, home) ||
            homeRoots.any { isWithin(absolute, it, true) } ||
            files.any { isWithin(absolute, it) } ||
            isCredentialTemp(absolute, credentialDir, PathOps.basename(comparisonPath(SourcePaths.authFile)))
    }
}

private suspend fun checkedSourcePath(absolute: String, denied: suspend (String) -> Boolean): String {
    fun refuse(): Nothing = throw IllegalStateException(
        "Access denied: $absolute is a protected location. Learner file tools cannot open it. " +
            "Do not paste credentials or private transcripts into chat. Use another source or a manually reviewed, non-sensitive excerpt.",
    )

    if (denied(absolute)) refuse()
    val real = realSourcePath(absolute)
    if (denied(real)) refuse()
    return real
}

/**
 * Relative/absent → home; leading ~ expands, ~user stays literal. Return
 * the CHECKED canonical location for IO, not an unchecked symlink alias.
 * These path checks are not protection against a hostile concurrent OS user.
 */
suspend fun resolveSourcePath(
    p: String? = null,
    policy: ResolvedFileAccessPolicy? = null,
): String {
    val home = SourcePaths.home
    val resolved = when {
        p.isNullOrEmpty() -> home
        p == "~" || p.startsWith("~/") || p.startsWith("~${PathOps.sep}") -> PathOps.join(home, p.substring(1))
        else -> PathOps.resolve(home, p)
    }
    return guardSourcePath(checkedSourcePath(resolved, sourcePathCheck(home)), policy)
}

/** The `sourceSearchRoots` result (the TS inline return object). */
data class SourceSearchRoots(
    val roots: List<String>,
    val notices: List<String>,
    val multiRoot: Boolean,
)

/**
 * Explicit paths retain their HOME meaning. Only an omitted directory in
 * restricted mode selects the union of available roots, never home.
 */
suspend fun sourceSearchRoots(
    p: String? = null,
    policy: ResolvedFileAccessPolicy? = null,
): SourceSearchRoots {
    val effective = policy ?: resolvePolicy()
    if (!p.isNullOrEmpty() || !effective.restricted) {
        return SourceSearchRoots(roots = listOf(resolveSourcePath(p, effective)), notices = emptyList(), multiRoot = false)
    }
    val notices = if (effective.unavailable.isNotEmpty()) {
        mutableListOf("Skipped ${effective.unavailable.size} unavailable allowed folder(s). Check File access settings")
    } else {
        mutableListOf()
    }
    val roots = mutableListOf<String>()
    var protectedRoots = 0
    for (folder in effective.folders) {
        try {
            roots.add(resolveSourcePath(folder, effective))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            protectedRoots++
        }
    }
    if (protectedRoots > 0) {
        notices.add("Skipped $protectedRoots protected allowed folder(s); sensitive-location denials cannot be overridden")
    }
    if (roots.isEmpty()) {
        throw IllegalStateException(
            "Access denied: no accessible allowed folders. Add or repair folders in Settings → Agent → Tools → File access.",
        )
    }
    return SourceSearchRoots(roots = roots, notices = notices, multiRoot = true)
}

/** JSON integer → Int without Long.toInt() wraparound (TS numbers don't wrap). */
internal fun Long.toIntClamped(): Int = when {
    this > Int.MAX_VALUE -> Int.MAX_VALUE
    this < Int.MIN_VALUE -> Int.MIN_VALUE
    else -> toInt()
}

/** pi's formatSize idiom (50KB prints as "50.0KB"). */
fun formatSize(bytes: Int): String {
    if (bytes < 1024) return "${bytes}B"
    // Exact stand-in for (bytes / 1024).toFixed(1): round half up to tenths.
    val tenths = (bytes.toLong() * 10 + 512) / 1024
    return "${tenths / 10}.${tenths % 10}KB"
}

/** The `capOutput` result (the TS inline return object). */
data class CapOutput(val content: String, val truncated: Boolean)

/** Cap output to MAX_OUTPUT_BYTES on whole lines, pi's truncateHead idiom. */
fun capOutput(lines: List<String>): CapOutput {
    val out = mutableListOf<String>()
    var bytes = 0
    for (line in lines) {
        val lineBytes = line.encodeToByteArray().size
        // Byte-identical to Buffer.byteLength([...out, line].join("\n")),
        // accumulated instead of re-joined on every iteration.
        val candidate = if (out.isEmpty()) lineBytes else bytes + 1 + lineBytes
        if (candidate > MAX_OUTPUT_BYTES) return CapOutput(out.joinToString("\n"), true)
        out.add(line)
        bytes = candidate
    }
    return CapOutput(out.joinToString("\n"), false)
}

/**
 * Expand top-level brace alternatives: '*.{ts,tsx}' → ['*.ts', '*.tsx'].
 * Nested braces are out of scope (pi's fd handles them; models rarely
 * emit them — a non-expanding literal match is the graceful fallback).
 */
fun expandBraces(pattern: String): List<String> {
    val open = pattern.indexOf('{')
    if (open == -1) return listOf(pattern)
    val close = pattern.indexOf('}', open)
    if (close == -1) return listOf(pattern)
    val before = pattern.substring(0, open)
    val after = pattern.substring(close + 1)
    val alts = mutableListOf<String>()
    for (alt in pattern.substring(open + 1, close).split(",")) {
        alts.addAll(expandBraces(before + alt + after))
    }
    return alts
}

private val REGEX_SPECIALS = ".*+?^" + '$' + "{}()|[]\\"

/**
 * Glob → anchored RegExp. '*' stays within a segment, '**' crosses '/',
 * '?' is one char, everything else literal.
 */
fun globToRegex(glob: String): Regex {
    val re = StringBuilder()
    var i = 0
    while (i < glob.length) {
        val c = glob[i]
        if (c == '*') {
            if (i + 1 < glob.length && glob[i + 1] == '*') {
                re.append("[\\s\\S]*")
                i++
                if (i + 1 < glob.length && glob[i + 1] == '/') i++ // '**/' also eats the slash
            } else {
                re.append("[^/]*")
            }
        } else if (c == '?') {
            re.append("[^/]")
        } else {
            if (REGEX_SPECIALS.indexOf(c) != -1) re.append('\\')
            re.append(c)
        }
        i++
    }
    return Regex("^$re\$")
}

/**
 * pi/fd's matching rule: a pattern with no slash matches against the
 * BASENAME at any depth; one with a slash matches the relative path, with
 * an implied leading `**`-slash prefix unless it is itself anchored (see
 * the code below — the literal sequence cannot appear in this comment
 * because it terminates block comments).
 */
fun matchGlob(relativePath: String, pattern: String): Boolean {
    val posix = relativePath.split(PathOps.sep).joinToString("/")
    val basename = posix.split("/").lastOrNull() ?: posix
    for (alt in expandBraces(pattern)) {
        if (!alt.contains("/")) {
            if (globToRegex(alt).matches(basename)) return true
        } else {
            var effective = alt
            if (!effective.startsWith("/") && !effective.startsWith("**/") && effective != "**") {
                effective = "**/$effective"
            }
            if (effective.startsWith("/")) effective = effective.substring(1)
            if (globToRegex(effective).matches(posix)) return true
        }
    }
    return false
}

/** The `walkFiles` result. */
data class WalkResult(val timedOut: Boolean, val aborted: Boolean)

/** The `walkFiles` options bag (policy snapshot + shared deadline). */
data class WalkOptions(
    val policy: ResolvedFileAccessPolicy? = null,
    val deadline: Long? = null,
)

/**
 * Depth-first walk under `root`, never entering EXCLUDED_DIR_NAMES or
 * sensitive locations (isSensitivePath).
 * `visit` receives absolute file paths; returning true STOPS the walk
 * (find's result limit). The deadline bounds a home-dir walk to
 * WALK_TIMEOUT_MS — partial results are the graceful degradation.
 *
 * RECONCILE: the reference's AbortSignal becomes a cooperative `cancelled`
 * poll (the same shape ToolExecuteContext carries); an abort yields partial
 * results, never a throw.
 */
suspend fun walkFiles(
    root: String,
    visit: suspend (filePath: String) -> Boolean,
    cancelled: (() -> Boolean)? = null,
    options: WalkOptions = WalkOptions(),
): WalkResult {
    val deadline = options.deadline ?: (epochMillis() + WALK_TIMEOUT_MS)
    var timedOut = false
    var aborted = false
    if (cancelled?.invoke() == true) return WalkResult(timedOut = false, aborted = true)
    val denied = sourcePathCheck()
    // A caller may supply an alias of home as its root. Start from the real
    // root and compare descendants against the same canonical protected roots.
    val realRoot = guardSourcePath(checkedSourcePath(PathOps.resolve(root), denied), options.policy)

    suspend fun walkDir(dir: String): Boolean {
        if (epochMillis() > deadline) {
            timedOut = true
            return true // stop
        }
        if (cancelled?.invoke() == true) {
            aborted = true
            return true // stop — abort yields partial results, not a throw
        }
        val entries = try {
            Files.current.list(dir)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false // unreadable dir (permissions): skip, keep walking
        }
        for (entry in entries) {
            if (epochMillis() > deadline) {
                timedOut = true
                return true
            }
            if (cancelled?.invoke() == true) {
                aborted = true
                return true
            }
            val full = PathOps.join(dir, entry.name)
            if (entry.isDirectory) {
                if (entry.name in EXCLUDED_DIR_NAMES || denied(full)) continue
                if (walkDir(full)) return true
            } else {
                if (denied(full)) continue
                if (visit(full)) return true
            }
            // RECONCILE: node's dirent distinguishes symlinks/other; the
            // FsEntry seam carries only isDirectory, so non-directories are
            // treated as files here. The platform list() MUST NOT report a
            // symlinked directory as isDirectory (pi's fd does not follow).
        }
        return false
    }

    walkDir(realRoot)
    return WalkResult(timedOut = timedOut, aborted = aborted)
}

/**
 * True if the first 8KB chunk contains a NUL byte — pi/rg's binary skip.
 *
 * RECONCILE: the seam has no partial read, so the whole file is read and the
 * first 8192 bytes are checked; the verdict is byte-identical.
 */
suspend fun isBinaryFile(filePath: String): Boolean {
    val bytes = Files.current.readBytes(filePath)
    val chunk = if (bytes.size > 8192) bytes.copyOfRange(0, 8192) else bytes
    return chunk.any { it == 0.toByte() }
}

/** The `truncateGrepLine` result. */
data class TruncatedLine(val text: String, val wasTruncated: Boolean)

/** pi's GREP_MAX_LINE_LENGTH line truncation (no mid-word care, hard cap). */
fun truncateGrepLine(line: String): TruncatedLine {
    if (line.length <= GREP_MAX_LINE_LENGTH) return TruncatedLine(text = line, wasTruncated = false)
    return TruncatedLine(text = "${line.substring(0, GREP_MAX_LINE_LENGTH)}… [truncated]", wasTruncated = true)
}
