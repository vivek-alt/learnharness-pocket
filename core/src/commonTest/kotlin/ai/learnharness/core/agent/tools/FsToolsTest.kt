package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.support.FakeFileSystem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/fs-tools.test.ts`.
 *
 * The learner-filesystem tools (sources v1, 2026-09-19): ls/find/grep as
 * pure-Node pi ports, read re-anchored to the home directory. All calls go
 * through absolute paths, except the tilde integration case which temporarily
 * points home resolution at a throwaway fixture. Never touch the real home.
 *
 * Fixture tree (tmpdir):
 *   notes/calculus.md         "The derivative measures force…"
 *   notes/linear.txt          eigenvector content
 *   notes/sub/hidden.md
 *   code/main.ts
 *   node_modules/skipme.txt   (excluded from walks)
 *   Library/alsoskip.txt      (excluded from walks)
 *   binary.bin                NUL byte — grep skips
 *
 * PORT ADAPTATION: the reference mounts real tmpdirs/symlinks through node:fs;
 * the port uses the in-memory `FakeFileSystem` (POSIX spellings, same tree,
 * same symlink semantics). The `~`/backslash cases run with
 * `PathOps.windows = false`, so backslash is literal (the reference's
 * non-Windows branch). The OS abort signal is the port's cooperative
 * `cancelled` poll (see RECONCILIATION → "Agent-loop seams"); the pre-aborted
 * find/grep cases are unreachable through `serverExecute` and are listed as
 * skipped below.
 */
class FsToolsTest {
    private lateinit var fs: FakeFileSystem

    private val root = "/lh-fs"

    @BeforeTest
    fun setUp() {
        PathOps.windows = false
        PathOps.cwd = "/"
        fs = FakeFileSystem()
        Files.install(fs)
        SourcePaths.install(home = "/lh-home", authFile = "/lh-private/keys.json")
        setFileAccessPolicy { FileAccessPolicy(restricted = false, folders = emptyList()) }
    }

    @AfterTest
    fun tearDown() {
        setFileAccessPolicy { FileAccessPolicy(restricted = false, folders = emptyList()) }
    }

    // ─── Fixture + helpers ───────────────────────────────────────────────────

    private fun setupFixture(base: String): String {
        fs.mkdir("$base/notes/sub")
        fs.mkdir("$base/code")
        fs.mkdir("$base/node_modules")
        fs.mkdir("$base/Library")
        fs.writeFile("$base/notes/calculus.md", "Calculus notes\nThe derivative measures force.\nChapter 1\n")
        fs.writeFile("$base/notes/linear.txt", "Eigenvectors keep their direction\nonly scaling remains\n")
        fs.writeFile("$base/notes/sub/hidden.md", "deep file about MU\n")
        fs.writeFile("$base/code/main.ts", "const x = 1;\nconst eigenvector = 'here';\n")
        fs.writeFile("$base/node_modules/skipme.txt", "eigenvector in node_modules\n")
        fs.writeFile("$base/Library/alsoskip.txt", "eigenvector in Library\n")
        fs.writeFile(
            "$base/binary.bin",
            byteArrayOf(0x00, 0x01, 0x02, 0x65, 0x69, 0x67, 0x03),
        )
        return base
    }

    private suspend fun withSensitiveHome(
        base: String,
        fn: suspend (home: String) -> Unit,
    ) {
        val home = setupFixture(base)
        val transcripts = "$home/.claude/projects/p/subagents"
        fs.mkdir(transcripts)
        fs.writeFile("$transcripts/agent-1.jsonl", "{\"text\":\"eigenvector sk-secret-token\"}\n")
        fs.mkdir("$home/.ssh")
        fs.writeFile("$home/.ssh/id_ed25519", "eigenvector PRIVATE KEY\n")
        fs.writeFile("$home/code/.env.local", "EIGENVECTOR_API_KEY=sk-secret-token\n")
        fs.symlink("$home/notes/keys", "$home/.ssh")
        fs.mkdir("$home/.claudette")
        fs.writeFile("$home/.claudette/ok.md", "eigenvector lookalike\n")
        SourcePaths.home = home
        fn(home)
    }

    /** Drive one tool's native execute and return the model-facing text
     *  (pi signature: execute(toolCallId, params, signal) → AgentToolResult). */
    private suspend fun runText(tool: AgentTool<*>, params: JsonElement): String {
        val result = tool.execute("c", params)
        val first = result.content.firstOrNull()
        assertTrue(first is LhTextBlock, "first content part is text")
        return (first as LhTextBlock).text
    }

    private fun textArgs(vararg pairs: Pair<String, Any>): JsonElement = buildJsonObject {
        for ((key, value) in pairs) {
            when (value) {
                is String -> put(key, value)
                is Int -> put(key, value)
                is Long -> put(key, value)
                is Boolean -> put(key, value)
                else -> error("unsupported test argument $key")
            }
        }
    }

    private fun assertDenied(regex: Regex, error: Throwable) {
        assertTrue(
            regex.containsMatchIn(error.message.orEmpty()),
            "expected $regex in: ${error.message}",
        )
    }

    // ─── glob helpers (fs-shared) ────────────────────────────────────────────

    @Test
    fun basenameModeAPatternWithoutASlashMatchesAtAnyDepth() {
        assertEquals(true, matchGlob("notes/sub/calculus.md", "*.md"))
        assertEquals(true, matchGlob("calculus.md", "*.md"))
        assertEquals(false, matchGlob("notes/calculus.md", "*.ts"))
    }

    @Test
    fun starDoesNotCrossSlashesDoubleStarDoes() {
        assertEquals(true, matchGlob("a/b/c.txt", "*.txt")) // basename mode
        assertEquals(true, matchGlob("src/x/a.spec.ts", "src/**/*.spec.ts"))
        assertEquals(false, matchGlob("other/x/a.spec.ts", "src/**/*.spec.ts"))
        assertEquals(true, matchGlob("src/a.spec.ts", "src/**/*.spec.ts"), "** covers zero dirs")
    }

    @Test
    fun slashPatternsGetAnImpliedDeepPrefixUnlessAnchored() {
        assertEquals(true, matchGlob("deep/nested/x/main.ts", "**/nested/**/main.ts"))
        assertEquals(
            false,
            matchGlob("x/main.ts", "nested/main.ts"),
            "no implied prefix for anchored-looking patterns",
        )
    }

    @Test
    fun braceAlternativesExpand() {
        assertEquals(listOf("*.ts", "*.tsx"), expandBraces("*.{ts,tsx}"))
        assertEquals(true, matchGlob("code/main.ts", "*.{ts,tsx,js}"))
        assertEquals(false, matchGlob("code/main.ts", "*.{js,jsx}"))
    }

    @Test
    fun questionMarkIsOneCharLiteralsAreEscaped() {
        assertEquals(true, globToRegex("a?c").matches("abc"))
        assertEquals(false, globToRegex("a?c").matches("ac"))
        assertEquals(true, matchGlob("a.b.txt", "a.b*"), "the dot is literal, not any-char")
    }

    // ─── resolveSourcePath (fs-shared) ───────────────────────────────────────

    @Test
    fun expandsALeadingTildeAndReturnsTheCanonicalLearnerHomePath() = runBlocking {
        val home = SourcePaths.home
        assertEquals(home, resolveSourcePath("~"))
        assertEquals("$home/notes/calculus.md", resolveSourcePath("~/notes/calculus.md"))
        assertEquals(
            "$home/notes/calculus.md",
            resolveSourcePath("~${PathOps.sep}notes${PathOps.sep}calculus.md"),
        )
    }

    @Test
    fun returnsCanonicalDefaultOrdinaryRelativeAndAbsolutePaths() = runBlocking {
        val home = SourcePaths.home
        val absolute = PathOps.join("/tmp", "course", "notes.md")
        assertEquals(home, resolveSourcePath())
        assertEquals(home, resolveSourcePath(""))
        assertEquals("$home/notes/calculus.md", resolveSourcePath("notes/calculus.md"))
        assertEquals(absolute, resolveSourcePath(absolute))
    }

    @Test
    fun backslashIsAHomeSeparatorOnlyOnWindows() = runBlocking {
        val home = SourcePaths.home
        val input = "~\\notes\\calculus.md"
        // PathOps.windows = false: the non-Windows branch keeps the input as
        // one literal segment under home (the reference's process.platform
        // ternary).
        assertEquals(PathOps.join(home, input), resolveSourcePath(input))
    }

    @Test
    fun tildeUserAndNonLeadingTildesStayLiteral() = runBlocking {
        val home = SourcePaths.home
        assertEquals(PathOps.join(home, "~other", "notes.md"), resolveSourcePath("~other/notes.md"))
        assertEquals(PathOps.join(home, "notes", "~draft.md"), resolveSourcePath("notes/~draft.md"))
        assertEquals(
            PathOps.join("/tmp", "~", "x.md"),
            resolveSourcePath(PathOps.join("/tmp", "~", "x.md")),
        )
    }

    // ─── learner tools share leading-tilde resolution ────────────────────────

    @Test
    fun canonicalizesAnExplicitlyAliasedSyntheticHomeWithoutChangingPathSemantics() = runBlocking {
        val home = setupFixture("$root/home-alias")
        val realHome = home
        val alias = "$home-alias"
        fs.symlink(alias, home)
        SourcePaths.home = alias
        assertEquals(alias, SourcePaths.home, "the caller retains the non-canonical HOME")
        assertTrue(alias != realHome)
        for (input in listOf(null, "", "~")) assertEquals(realHome, resolveSourcePath(input))
        for (input in listOf(
            "notes/calculus.md",
            "~/notes/calculus.md",
            "~${PathOps.sep}notes${PathOps.sep}calculus.md",
        )) {
            assertEquals("$realHome/notes/calculus.md", resolveSourcePath(input))
        }
        assertEquals("$realHome/~other/notes.md", resolveSourcePath("~other/notes.md"))
        assertEquals("$realHome/notes/~draft.md", resolveSourcePath("notes/~draft.md"))
        val backslash = "~\\notes\\calculus.md"
        assertEquals(PathOps.join(realHome, backslash), resolveSourcePath(backslash))
        assertTrue(
            runText(readTool, textArgs("path" to "~/notes/calculus.md"))
                .contains("The derivative measures force"),
        )
        val seen = mutableListOf<String>()
        walkFiles(
            alias,
            visit = { file ->
                assertTrue(file.startsWith(realHome + PathOps.sep), "walk emits canonical file paths")
                seen.add(PathOps.relative(realHome, file).split(PathOps.sep).joinToString("/"))
                false
            },
        )
        assertTrue(seen.contains("notes/calculus.md"))
        assertTrue(!seen.any { it.startsWith("node_modules/") || it.startsWith("Library/") })
        assertEquals(alias, SourcePaths.home, "tool execution does not rewrite caller configuration")
    }

    @Test
    fun readLsFindAndGrepReachTheSameSyntheticHome() = runBlocking {
        val home = setupFixture("$root/home")
        SourcePaths.home = home
        assertEquals(home, SourcePaths.home)
        val read = runText(readTool, textArgs("path" to "~/notes/calculus.md"))
        assertTrue(Regex("The derivative measures force").containsMatchIn(read), read)
        val listed = runText(lsTool, textArgs("path" to "~/notes"))
        assertTrue(Regex("calculus\\.md").containsMatchIn(listed), listed)
        val found = runText(findTool, textArgs("path" to "~/notes", "pattern" to "*.md"))
        assertTrue(Regex("calculus\\.md").containsMatchIn(found), found)
        val matched = runText(grepTool, textArgs("path" to "~/notes", "pattern" to "derivative"))
        assertTrue(
            Regex("calculus\\.md:2: The derivative measures force").containsMatchIn(matched),
            matched,
        )
    }

    // ─── sensitive locations under home are off-limits ───────────────────────

    @Test
    fun isSensitivePathMatchesListedDirsDotenvFilesAndNothingThatMerelyLooksAlike() {
        val home = "/tmp/h"
        assertEquals(true, isSensitivePath("$home/.claude", home))
        assertEquals(true, isSensitivePath("$home/.claude/projects/x.jsonl", home))
        assertEquals(true, isSensitivePath("$home/.SSH/id_rsa", home))
        assertEquals(true, isSensitivePath("$home/.config/gcloud/credentials.db", home))
        assertEquals(true, isSensitivePath("$home/Library/Keychains/login.keychain-db", home))
        assertEquals(true, isSensitivePath("$home/work/.env", home))
        assertEquals(true, isSensitivePath("/tmp/elsewhere/.env.production", home))
        assertEquals(false, isSensitivePath(home, home))
        assertEquals(false, isSensitivePath("$home/.claudette/ok.md", home))
        assertEquals(false, isSensitivePath("$home/notes/claude.md", home))
        assertEquals(false, isSensitivePath("$home/.config/nvim/init.lua", home))
        assertEquals(false, isSensitivePath("$home/notes/environment.md", home))
        assertEquals(false, isSensitivePath("/tmp/.ssh/id_rsa", home))
    }

    @Test
    fun walkFilesNeverEntersThem() = runBlocking {
        withSensitiveHome("$root/sensitive-walk") { home ->
            val seen = mutableListOf<String>()
            walkFiles(
                home,
                visit = { file ->
                    seen.add(PathOps.relative(home, file).split(PathOps.sep).joinToString("/"))
                    false
                },
            )
            assertTrue(seen.contains("notes/calculus.md"))
            assertTrue(seen.contains(".claudette/ok.md"), "a lookalike name is still walked")
            assertTrue(
                !seen.any { it.startsWith(".claude/") || it.startsWith(".ssh/") || it.endsWith(".env.local") },
                seen.joinToString(", "),
            )
        }
    }

    @Test
    fun findAndGrepFromHomeSkipTranscriptsKeysAndDotenvFiles() = runBlocking {
        withSensitiveHome("$root/sensitive-tools") {
            val found = runText(findTool, textArgs("pattern" to "**/subagents/*.jsonl"))
            assertEquals("No files found matching pattern", found)
            val matched = runText(grepTool, textArgs("pattern" to "sk-secret-token"))
            assertEquals("No matches found", matched)
            val ordinary = runText(grepTool, textArgs("pattern" to "eigenvector", "ignoreCase" to true))
            assertTrue(Regex("notes/linear\\.txt:1:").containsMatchIn(ordinary), ordinary)
            assertTrue(
                !Regex("\\.claude/|\\.ssh/|\\.env").containsMatchIn(ordinary),
                ordinary,
            )
        }
    }

    @Test
    fun explicitPathsAreRefusedByReadLsFindAndGrepSymlinksIncluded() = runBlocking {
        withSensitiveHome("$root/sensitive-explicit") { home ->
            val denied = Regex("Access denied: .* is a protected location")
            assertDenied(denied, assertFailsWith<Exception> {
                readTool.execute("c", textArgs("path" to "~/.ssh/id_ed25519"))
            })
            assertDenied(denied, assertFailsWith<Exception> {
                readTool.execute("c", textArgs("path" to "$home/code/.env.local"))
            })
            assertDenied(denied, assertFailsWith<Exception> {
                readTool.execute("c", textArgs("path" to "~/notes/keys/id_ed25519"))
            })
            assertDenied(denied, assertFailsWith<Exception> {
                lsTool.execute("c", textArgs("path" to "~/.claude"))
            })
            assertDenied(denied, assertFailsWith<Exception> {
                findTool.execute("c", textArgs("path" to ".claude/projects", "pattern" to "*.jsonl"))
            })
            assertDenied(denied, assertFailsWith<Exception> {
                grepTool.execute("c", textArgs("path" to "~/.ssh", "pattern" to "KEY"))
            })
            assertTrue(
                runText(readTool, textArgs("path" to "~/.claudette/ok.md")).contains("lookalike"),
            )
        }
    }

    // ─── ls (pi port) ────────────────────────────────────────────────────────

    @Test
    fun listsSortedDirsSuffixedDotfilesIncluded() = runBlocking {
        val fixture = setupFixture("$root/ls")
        SourcePaths.home = fixture
        val out = runText(lsTool, textArgs("path" to fixture))
        assertTrue(out.contains("code/"))
        assertTrue(out.contains("notes/"))
        assertTrue(out.contains("binary.bin"))
        // sorted alphabetically, case-insensitive
        val lines = out.split("\n").filter { !it.startsWith("[") }
        val sorted = lines.sortedBy { it.lowercase() }
        assertEquals(sorted, lines)
    }

    @Test
    fun honorsTheEntryLimitWithPisTruncationNotice() = runBlocking {
        val fixture = setupFixture("$root/ls-limit")
        SourcePaths.home = fixture
        val out = runText(lsTool, textArgs("path" to fixture, "limit" to 2))
        assertTrue(Regex("\\[Truncated: 2 entries limit\\]").containsMatchIn(out), out)
    }

    @Test
    fun missingPathAndNonDirectoryThrowTheModelSeesTheError() = runBlocking {
        val fixture = setupFixture("$root/ls-errors")
        SourcePaths.home = fixture
        val missing = assertFailsWith<Exception> {
            lsTool.execute("c", textArgs("path" to "/nonexistent/xyz"))
        }
        assertTrue(Regex("Path not found").containsMatchIn(missing.message.orEmpty()), missing.message)
        val notDir = assertFailsWith<Exception> {
            lsTool.execute("c", textArgs("path" to "$fixture/binary.bin"))
        }
        assertTrue(Regex("Not a directory").containsMatchIn(notDir.message.orEmpty()), notDir.message)
    }

    // ─── find (pi port) ──────────────────────────────────────────────────────

    @Test
    fun findsByGlobRelativizedToTheSearchRoot() = runBlocking {
        val fixture = setupFixture("$root/find")
        val out = runText(findTool, textArgs("pattern" to "*.md", "path" to fixture))
        assertTrue(out.contains("notes/calculus.md"))
        assertTrue(out.contains("notes/sub/hidden.md"))
        assertTrue(!out.contains(fixture), "paths are relative, not absolute")
    }

    @Test
    fun neverEntersNodeModulesOrLibrary() = runBlocking {
        val fixture = setupFixture("$root/find-excluded")
        val out = runText(findTool, textArgs("pattern" to "*.txt", "path" to fixture))
        assertTrue(!out.contains("node_modules"))
        assertTrue(!out.contains("Library"))
        assertTrue(out.contains("notes/linear.txt"))
    }

    @Test
    fun resultLimitCarriesPisNotice() = runBlocking {
        val fixture = setupFixture("$root/find-limit")
        val out = runText(findTool, textArgs("pattern" to "*", "path" to fixture, "limit" to 2))
        assertTrue(Regex("\\[2 results limit reached\\]").containsMatchIn(out), out)
    }

    @Test
    fun noMatchMessageMatchesPi() = runBlocking {
        val fixture = setupFixture("$root/find-nomatch")
        val out = runText(findTool, textArgs("pattern" to "*.nomatch", "path" to fixture))
        assertEquals("No files found matching pattern", out)
    }

    @Test
    fun slashPatternsMatchPathsNotBasenames() = runBlocking {
        val fixture = setupFixture("$root/find-slash")
        val out = runText(findTool, textArgs("pattern" to "notes/**/*.md", "path" to fixture))
        assertTrue(out.contains("notes/sub/hidden.md"))
        assertTrue(!out.contains("code/"))
    }

    // ─── grep (pi port) ──────────────────────────────────────────────────────

    @Test
    fun formatsMatchesPiStyleRelLineText() = runBlocking {
        val fixture = setupFixture("$root/grep")
        // case-sensitive: the lowercase "eigenvector" hits main.ts but NOT
        // linear.txt's capital-E "Eigenvectors" (that case lives below).
        val out = runText(grepTool, textArgs("pattern" to "eigenvector", "path" to fixture))
        assertEquals("code/main.ts:2: const eigenvector = 'here';", out)
        assertTrue(!out.contains("node_modules"), "excluded dirs are not searched")
        assertTrue(!out.contains("Library"))
        assertTrue(!out.contains("binary.bin"), "binary files are skipped")
    }

    @Test
    fun ignoreCaseAndLiteralFlags() = runBlocking {
        val fixture = setupFixture("$root/grep-flags")
        val icase = runText(
            grepTool,
            textArgs("pattern" to "EIGENVECTOR", "path" to fixture, "ignoreCase" to true),
        )
        assertTrue(Regex("linear\\.txt:1:").containsMatchIn(icase), icase)
        val literal = runText(
            grepTool,
            textArgs("pattern" to "e.gen", "literal" to true, "path" to "$fixture/code"),
        )
        assertEquals("No matches found", literal, "dots are literal when literal=true")
    }

    @Test
    fun contextLinesUseTheDashFormat() = runBlocking {
        val fixture = setupFixture("$root/grep-context")
        val out = runText(grepTool, textArgs("pattern" to "scaling", "path" to fixture, "context" to 1))
        assertTrue(
            Regex("notes/linear\\.txt:2: only scaling remains").containsMatchIn(out),
            "the match line uses colons",
        )
        assertTrue(
            Regex("notes/linear\\.txt-1- Eigenvectors keep their direction").containsMatchIn(out),
            "context before uses dashes",
        )
        assertTrue(
            Regex("notes/linear\\.txt-3- $").containsMatchIn(out),
            "context after (empty line) uses dashes",
        )
    }

    @Test
    fun globFilterRestrictsFiles() = runBlocking {
        val fixture = setupFixture("$root/grep-glob")
        val out = runText(grepTool, textArgs("pattern" to "eigenvector", "path" to fixture, "glob" to "*.ts"))
        assertTrue(Regex("main\\.ts:2:").containsMatchIn(out), out)
        assertTrue(!out.contains("linear.txt"))
    }

    @Test
    fun singleFileSearchPrintsBasenameMatchLimitNoticesPiStyle() = runBlocking {
        val fixture = setupFixture("$root/grep-single")
        val file = "$fixture/notes/calculus.md"
        val out = runText(grepTool, textArgs("pattern" to "e", "path" to file))
        assertTrue(Regex("^calculus\\.md:1: ").containsMatchIn(out), "basename for a single-file search")
        val limited = runText(grepTool, textArgs("pattern" to "e", "path" to file, "limit" to 1))
        assertTrue(Regex("\\[1 matches limit reached\\]").containsMatchIn(limited), limited)
    }

    @Test
    fun noMatchMessageMatchesPiGrep() = runBlocking {
        val fixture = setupFixture("$root/grep-nomatch")
        val out = runText(grepTool, textArgs("pattern" to "zzzz", "path" to fixture))
        assertEquals("No matches found", out)
    }

    // ─── read (home-anchored re-port) ────────────────────────────────────────

    @Test
    fun readsAFixtureFileVerbatimThroughTheSharedSliceMachinery() = runBlocking {
        val fixture = setupFixture("$root/read")
        val out = runText(readTool, textArgs("path" to "$fixture/notes/linear.txt"))
        assertTrue(Regex("Eigenvectors keep their direction").containsMatchIn(out), out)
    }

    // ─── abort plumbing (the 2026-09-19 cascade fix) ─────────────────────────

    @Test
    fun walkFilesStopsPromptlyWhenTheSignalAbortsMidWalk() = runBlocking {
        val base = "$root/abort"
        fs.mkdir(base)
        for (i in 0 until 20) fs.writeFile("$base/f$i.txt", "needle\n")
        var cancelled = false
        var visited = 0
        val result = walkFiles(
            base,
            visit = {
                visited++
                if (visited == 3) cancelled = true // deterministic: abort from inside the walk
                false
            },
            cancelled = { cancelled },
        )
        assertEquals(true, result.aborted)
        assertEquals(false, result.timedOut)
        assertTrue(visited < 20, "the walk stopped early")
    }

    // SKIPPED (documented divergence): "find honors a pre-aborted signal" and
    // "grep honors a pre-aborted signal" drive an AbortSignal into execute.
    // `serverExecute` builds the context with an inert `cancelled` poll
    // (ToolExecute.kt; ToolAbortTest pins the same divergence), so the tests
    // are unreachable through the native execute. "grep aborts mid-run with
    // partial results" has the same shape.
}
