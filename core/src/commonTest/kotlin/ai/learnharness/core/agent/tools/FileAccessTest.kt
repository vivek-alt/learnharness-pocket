package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.subagents.PdfReaderOptions
import ai.learnharness.core.agent.subagents.runPdfReaderAgent
import ai.learnharness.core.contracts.ImageSnapshot
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.ModelCost
import ai.learnharness.core.contracts.PdfToolInput
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.LhImageBlock
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.ports.CreateJobInit
import ai.learnharness.core.ports.JobPatch
import ai.learnharness.core.ports.JobStore
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.support.FAKE_PNG_BYTES
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeFileSystem
import ai.learnharness.core.support.FakeImageProcessing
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
 * Port of `reference/tests/file-access.test.ts`.
 *
 * Covers the optional folder policy (finishing lickbot #157), the mandatory
 * protected-location denials, multi-root discovery, the shared per-call
 * policy snapshot, and the shared gate across every learner-source surface.
 *
 * DOCUMENTED ADAPTATIONS / SKIPS:
 * - Real temp dirs + junctions are modeled with `FakeFileSystem` symlinks
 *   (same realpath/containment semantics; `PathOps.windows = false`).
 * - The reference's `{ restricted: "yes" }` malformed-policy case is
 *   unrepresentable in the typed Kotlin [FileAccessPolicy]; the same
 *   fail-closed guard is pinned through the invalid-folder entry.
 * - "queued PDF/annotation starts use fresh permissions…" needs the job runner
 *   + replay store (job infrastructure), and "the researcher's job-scoped PDF
 *   tools retain their own independent boundary" needs a real PDF extractor;
 *   both are skipped here.
 * - The whole "settings parsing and UI" group (parseAgentSettingsBody /
 *   sanitizeUserSettings / expandFolder and the React SSR cases) is server/
 *   UI-layer, outside the pure file-tool suites.
 */
class FileAccessTest {
    private lateinit var fs: FakeFileSystem

    private val root = "/lh-folder-access"
    private val home = "$root/home"
    private val a = "$home/StudyA"
    private val b = "$root/mount/StudyB"
    private val outside = "$home/Outside"
    private val auth = "$root/private/keys.json"
    private val data = "$root/private/data"

    private val notesA = "$a/notes.md"
    private val notesB = "$b/notes.md"

    private var policy: FileAccessPolicy = FileAccessPolicy(restricted = false, folders = emptyList())

    private val boundary = Regex("Access denied: .*allowed folders")
    private val mandatory = Regex("Access denied: .*protected location")

    @BeforeTest
    fun setUp() {
        PathOps.windows = false
        PathOps.cwd = "/"
        fs = FakeFileSystem()
        Files.install(fs)
        SourcePaths.install(home = home, authFile = auth)
        writeFixture()
        policy = FileAccessPolicy(restricted = false, folders = emptyList())
        setFileAccessPolicy { policy }
        ImageProcessingPipeline.install(FakeImageProcessing())
    }

    @AfterTest
    fun tearDown() {
        setFileAccessPolicy { FileAccessPolicy(restricted = false, folders = emptyList()) }
        // Restore the failing-closed default shape so a later suite never sees
        // this fake's decoder.
        ImageProcessingPipeline.install(object : ImageProcessing {
            override suspend fun detectImageMime(bytes: ByteArray, path: String): String? = null
            override suspend fun processImage(bytes: ByteArray, mimeType: String): ProcessedImage =
                ProcessedImage(ok = false, message = "[Image omitted: could not be converted to a supported inline image.]")
        })
    }

    private fun write(file: String, text: String) {
        fs.writeFile(file, text)
    }

    private fun writeBytes(file: String, bytes: ByteArray) {
        fs.writeFile(file, bytes)
    }

    private fun dirLink(target: String, alias: String) {
        fs.symlink(alias, target)
    }

    private fun writeFixture() {
        write(notesA, "shared course marker A\n")
        write(notesB, "shared course marker B\n")
        write("$a/nested/more.md", "shared course marker nested\n")
        write("$a/..notes/literal.md", "literal dot-prefix\n")
        write("$outside/secret.txt", "OUTSIDE_ONLY_MARKER\n")
        write("$home/StudyA-old/secret.txt", "OUTSIDE_ONLY_MARKER\n")
        write(auth, "SYNTHETIC_CREDENTIAL_MARKER\n")
        write("$home/.ssh/key", "SYNTHETIC_CREDENTIAL_MARKER\n")
        write("$a/.env.example", "SYNTHETIC_CREDENTIAL_MARKER\n")
        write("$data/chats/session.json", "ordinary learning record\n")
        write("$root/private/logs/main.log", "ordinary application log\n")
        writeBytes("$a/image.png", FAKE_PNG_BYTES)
        writeBytes("$outside/image.png", FAKE_PNG_BYTES)
        write("$a/sample.pdf", "PDF")
        write("$outside/sample.pdf", "PDF")
        dirLink(outside, "$a/escape")
        dirLink(a, "$root/alias-a")
        dirLink(b, "$a/other-root")
    }

    // ─── Tool drivers ────────────────────────────────────────────────────────

    private suspend fun text(tool: AgentTool<*>, input: JsonElement): String {
        val result = tool.execute("folder-test", input)
        val first = result.content.firstOrNull()
        assertTrue(first is LhTextBlock, "first content part is text")
        return (first as LhTextBlock).text
    }

    private fun args(vararg pairs: Pair<String, String>): JsonElement = buildJsonObject {
        for ((key, value) in pairs) put(key, value)
    }

    private fun assertDenied(regex: Regex, error: Throwable) {
        assertTrue(
            regex.containsMatchIn(error.message.orEmpty()),
            "expected $regex in: ${error.message}",
        )
    }

    // ─── optional folder policy (finishing lickbot #157) ─────────────────────

    @Test
    fun offRetainsBroadReadsEvenWithASavedFolderListAndNoWholeAppDataBan() = runBlocking {
        policy = FileAccessPolicy(restricted = false, folders = listOf(a))
        assertTrue(text(readTool, args("path" to "$outside/secret.txt")).contains("OUTSIDE_ONLY"))
        assertTrue(
            text(readTool, args("path" to "$data/chats/session.json")).contains("ordinary learning"),
        )
        assertTrue(
            text(readTool, args("path" to "$root/private/logs/main.log"))
                .contains("ordinary application"),
        )
        assertEquals(home, resolveSourcePath())
        assertTrue(text(lsTool, buildJsonObject {}).contains("StudyA/"))
    }

    @Test
    fun onEmptyBlocksEveryFilesystemEntryPointWithNoFallback() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = emptyList())
        assertDenied(boundary, assertFailsWith<Exception> {
            readTool.execute("x", args("path" to notesA))
        })
        assertDenied(Regex("no accessible allowed folders"), assertFailsWith<Exception> {
            lsTool.execute("x", buildJsonObject {})
        })
        assertDenied(Regex("no accessible allowed folders"), assertFailsWith<Exception> {
            findTool.execute("x", args("pattern" to "*"))
        })
        assertDenied(Regex("no accessible allowed folders"), assertFailsWith<Exception> {
            grepTool.execute("x", args("pattern" to "course"))
        })
        var walked = false
        assertDenied(boundary, assertFailsWith<Exception> {
            walkFiles(a, visit = { walked = true; false })
        })
        assertTrue(!walked, "must not walk")
    }

    @Test
    fun explicitRelativeAndTildePathsRemainHomeRelativeNeverFirstFolderRelative() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf(a, b))
        assertEquals(notesA, resolveSourcePath("StudyA/notes.md"))
        assertEquals(notesA, resolveSourcePath("~/StudyA/notes.md"))
        assertEquals("$a/..notes/literal.md", resolveSourcePath("$a/..notes/literal.md"))
        assertDenied(boundary, assertFailsWith<Exception> { resolveSourcePath("notes.md") })
        assertDenied(boundary, assertFailsWith<Exception> {
            resolveSourcePath("StudyA/../Outside/secret.txt")
        })
        assertDenied(boundary, assertFailsWith<Exception> {
            resolveSourcePath("$home/StudyA-old/secret.txt")
        })
        assertEquals(notesA, guardSourcePath("$root/alias-a/notes.md"))
    }

    @Test
    fun sourceSymlinksCannotEscapeButAliasesIntoAnAllowedTargetWork() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf(a))
        assertDenied(boundary, assertFailsWith<Exception> {
            readTool.execute("x", args("path" to "$a/escape/secret.txt"))
        })
        assertDenied(boundary, assertFailsWith<Exception> {
            readTool.execute("x", args("path" to "$a/other-root/notes.md"))
        })
        assertTrue(
            text(readTool, args("path" to "$root/alias-a/notes.md")).contains("marker A"),
        )
        val listed = text(lsTool, args("path" to a))
        assertTrue(!Regex("escape|other-root").containsMatchIn(listed), listed)
        assertEquals("No matches found", text(grepTool, args("pattern" to "OUTSIDE_ONLY_MARKER")))
    }

    @Test
    fun mandatoryNamedCanonicalDenialsWinEvenWhenAParentIsExplicitlyAllowed() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf(root))
        for (file in listOf(auth, "$home/.ssh/key", "$a/.env.example")) {
            assertDenied(mandatory, assertFailsWith<Exception> {
                readTool.execute("x", args("path" to file))
            })
            assertDenied(mandatory, assertFailsWith<Exception> {
                grepTool.execute("x", args("path" to file, "pattern" to "x"))
            })
        }
        assertEquals("No matches found", text(grepTool, args("pattern" to "SYNTHETIC_CREDENTIAL_MARKER")))
        assertTrue(
            text(readTool, args("path" to "$data/chats/session.json")).contains("ordinary learning"),
        )
    }

    @Test
    fun unknownMalformedProviderDataFailsClosedRatherThanBecomingOff() = runBlocking {
        setFileAccessPolicy {
            FileAccessPolicy(
                restricted = true,
                folders = emptyList(),
                error = "File-access configuration cannot be read reliably",
            )
        }
        assertDenied(Regex("configuration cannot be read"), assertFailsWith<Exception> {
            readTool.execute("x", args("path" to notesA))
        })
        // `{ restricted: "yes" }` cannot exist in the typed policy; a malformed
        // folder entry exercises the same fail-closed configuration guard.
        setFileAccessPolicy { FileAccessPolicy(restricted = true, folders = listOf("relative")) }
        assertDenied(Regex("configuration error"), assertFailsWith<Exception> {
            lsTool.execute("x", buildJsonObject {})
        })
    }

    @Test
    fun isWithinIsSegmentAwareIncludingOrdinaryDotDotPrefixNames() {
        assertTrue(isWithin("$a/nested/notes", a))
        assertTrue(isWithin("$a/..notes/notes", a))
        assertTrue(!isWithin("$a-old", a))
        assertTrue(!isWithin(PathOps.dirname(a), a))
    }

    // ─── default multi-root discovery ────────────────────────────────────────

    @Test
    fun searchesAllRootsWithAbsoluteUnambiguousResultsExplicitSearchesStayRelative() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf(a, b))
        val found = text(findTool, args("pattern" to "notes.md"))
        assertEquals(setOf(notesA, notesB), found.split("\n").toSet())
        val matches = text(grepTool, args("pattern" to "shared course marker", "glob" to "notes.md"))
        assertTrue(matches.contains("$notesA:1: shared course marker A"), matches)
        assertTrue(matches.contains("$notesB:1: shared course marker B"), matches)
        assertEquals("notes.md", text(findTool, args("path" to "StudyA", "pattern" to "notes.md")))
        assertEquals(
            "notes.md:1: shared course marker A",
            text(grepTool, args("path" to a, "pattern" to "marker A")),
        )
    }

    @Test
    fun lsWithoutAPathListsRootsNotTheirContents() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf(a, b))
        val listed = text(lsTool, buildJsonObject {})
        assertEquals("Allowed folders:\n$a\n$b", listed)
        assertTrue(!Regex("notes\\.md|image\\.png").containsMatchIn(listed), listed)
    }

    @Test
    fun deduplicatesAliasesAndOverlappingRootsWithoutDuplicatingFileHits() = runBlocking {
        policy = FileAccessPolicy(
            restricted = true,
            folders = listOf("$a/nested", b, a, "$root/alias-a"),
        )
        val resolved = resolvePolicy()
        assertEquals(setOf(a, b), resolved.folders.toSet())
        val found = text(findTool, args("pattern" to "*.md")).split("\n")
        assertEquals(1, found.count { it == "$a/nested/more.md" })
        assertEquals(1, found.count { it == notesA })
        assertEquals(1, found.count { it == notesB })
    }

    @Test
    fun sharesFindGrepResultLimitsAcrossRoots() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf(a, b))
        val found = text(findTool, args("pattern" to "notes.md", "limit" to "1"))
        assertEquals(1, found.split("\n").count { it.endsWith("notes.md") })
        assertTrue(Regex("1 results limit").containsMatchIn(found), found)
        val matched = text(grepTool, args("pattern" to "shared", "glob" to "notes.md", "limit" to "1"))
        assertEquals(1, matched.split("\n").count { it.contains(":1:") })
        assertTrue(Regex("1 matches limit").containsMatchIn(matched), matched)
    }

    @Test
    fun retainsUnavailableRootsWithANoticeAndNeverFallsBackIfNoneAreUsable() = runBlocking {
        val missing = "$root/unmounted"
        policy = FileAccessPolicy(restricted = true, folders = listOf(missing, a))
        assertTrue(
            Regex("Skipped 1 unavailable").containsMatchIn(text(findTool, args("pattern" to "notes.md"))),
        )
        assertTrue(
            Regex("No matches found\n\n\\[Skipped 1 unavailable")
                .containsMatchIn(text(grepTool, args("pattern" to "nothing matches"))),
        )
        assertTrue(policy.folders.contains(missing), "the preference is retained")
        policy = FileAccessPolicy(restricted = true, folders = listOf(missing))
        assertDenied(Regex("no accessible allowed folders"), assertFailsWith<Exception> {
            findTool.execute("x", args("pattern" to "*"))
        })
        assertDenied(Regex("no accessible allowed folders"), assertFailsWith<Exception> {
            lsTool.execute("x", buildJsonObject {})
        })
    }

    @Test
    fun aProtectedSelectedRootCannotOverrideMandatoryDenials() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf("$home/.ssh", a))
        assertTrue(
            Regex("Skipped 1 protected").containsMatchIn(text(findTool, args("pattern" to "notes.md"))),
        )
        assertEquals(a, sourceSearchRoots().roots[0])
    }

    @Test
    fun walkersAcceptOneSharedDeadlineAcrossMultipleRoots() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf(a, b))
        val snapshot = resolvePolicy()
        // The reference mocks Date.now and hands both walks one deadline. The
        // port's clock is the platform epoch; WalkOptions.deadline IS the seam,
        // so the shared-budget shape is pinned by an unexpired then an expired
        // deadline.
        val now = epochMillis()
        var first = 0
        walkFiles(
            a,
            visit = { first++; false },
            options = WalkOptions(policy = snapshot, deadline = now + WALK_TIMEOUT_MS),
        )
        var second = 0
        val result = walkFiles(
            b,
            visit = { second++; false },
            options = WalkOptions(policy = snapshot, deadline = now - 1),
        )
        assertTrue(first > 0)
        assertEquals(0, second)
        assertEquals(true, result.timedOut)
    }

    // ─── live policy and all learner-source surfaces ─────────────────────────

    @Test
    fun existingToolInstancesHonorSubsequentChangesWhileARunningWalkCanFinish() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf(a))
        assertTrue(text(readTool, args("path" to notesA)).contains("marker A"))
        var visits = 0
        walkFiles(a, visit = {
            visits++
            policy = FileAccessPolicy(restricted = true, folders = listOf(b))
            false
        })
        assertTrue(visits > 1)
        assertDenied(boundary, assertFailsWith<Exception> {
            readTool.execute("x", args("path" to notesA))
        })
        assertTrue(text(readTool, args("path" to notesB)).contains("marker B"))
        policy = FileAccessPolicy(restricted = false, folders = listOf(b))
        assertTrue(text(readTool, args("path" to notesA)).contains("marker A"))
    }

    @Test
    fun proberTeacherPracticeModelBoundReadPdfAndImagesAllShareTheGate() = runBlocking {
        policy = FileAccessPolicy(restricted = true, folders = listOf(a))
        val chatStore = CountingChatStore()
        val jobs = CountingJobStore()
        val searchAvailable: (() -> Boolean)? = null
        val spawnJob: (JobRecord, JsonElement) -> Unit = { _, _ -> }
        val deliverSteer: (SteerMessage) -> Unit = { }

        val proberCtx = object : ProberToolContext {
            override val chatId = "synthetic"
            override val chatStore = chatStore
            override val deliver = deliverSteer
            override val jobStore = jobs
            override val spawn = spawnJob
            override val searchAvailable = searchAvailable
            override val graphStore = null
        }
        val teacherCtx = object : TeacherToolContext {
            override val chatId = "synthetic"
            override val chatStore = chatStore
            override val jobStore = jobs
            override val spawn = spawnJob
            override val searchAvailable = searchAvailable
        }
        val jobCtx = object : JobToolContext {
            override val chatId = "synthetic"
            override val jobStore = jobs
            override val spawn = spawnJob
            override val searchAvailable = searchAvailable
        }
        val practiceCtx = object : PracticeToolContext {
            override val chatId = "synthetic"
            override val chatStore = chatStore
            override val graphNodes = null
            override val graph = null
            override val jobs = jobCtx
        }

        val toolSets = listOf(
            createProberTools(proberCtx),
            createTeacherTools(teacherCtx),
            practiceTools(practiceCtx),
        )
        for (tools in toolSets) {
            assertDenied(boundary, assertFailsWith<Exception> {
                tools["read"]!!.execute("x", args("path" to "$outside/secret.txt"))
            })
            assertDenied(boundary, assertFailsWith<Exception> {
                tools["ls"]!!.execute("x", args("path" to outside))
            })
            assertDenied(boundary, assertFailsWith<Exception> {
                tools["find"]!!.execute("x", args("path" to outside, "pattern" to "*"))
            })
            assertDenied(boundary, assertFailsWith<Exception> {
                tools["grep"]!!.execute("x", args("path" to outside, "pattern" to "x"))
            })
            assertDenied(boundary, assertFailsWith<Exception> {
                tools["pdf"]!!.execute("x", args("path" to "$outside/sample.pdf", "question" to "?"))
            })
            tools["show_image"]?.let { showImage ->
                assertDenied(boundary, assertFailsWith<Exception> {
                    showImage.execute("x", args("path" to "$outside/image.png"))
                })
            }
            tools["visual"]?.let { visual ->
                assertDenied(boundary, assertFailsWith<Exception> {
                    visual.execute("x", args("brief" to "mark", "image" to "$outside/image.png"))
                })
            }
        }

        val modelRead = createReadTool(ReadModel(input = listOf("text", "image")))
        assertDenied(boundary, assertFailsWith<Exception> {
            modelRead.execute("x", args("path" to "$outside/image.png"))
        })
        assertDenied(boundary, assertFailsWith<Exception> {
            loadLearnerImage("$outside/image.png")
        })
        val showImageCtx = object : ShowImageContext {
            override val chatId = "synthetic"
            override val chatStore = chatStore
        }
        assertDenied(boundary, assertFailsWith<Exception> {
            createShowImageTool(showImageCtx).execute("x", args("path" to "$outside/image.png"))
        })

        var modelCalls = 0
        val engine = PiEngine(
            model = fauxModel,
            streamFn = StreamFunction { _, _, _, _ ->
                modelCalls++
                throw IllegalStateException("must not call")
            },
        )
        val result = runPdfReaderAgent(
            PdfToolInput(path = "$outside/sample.pdf", question = "?"),
            PdfReaderOptions(engine = engine),
        )
        assertTrue(Regex("^PDF failed: Access denied:").containsMatchIn(result.brief), result.brief)
        assertEquals(0, modelCalls)
        assertEquals(0, chatStore.snapshots)
        assertEquals(0, jobs.created)
        assertEquals(2, readTool.execute("x", args("path" to "$a/image.png")).content.size)
        assertTrue(
            readTool.execute("x", args("path" to "$a/image.png")).content[1] is LhImageBlock,
        )
    }

    // SKIPPED: "queued PDF/annotation starts use fresh permissions…" (job
    // runner/replay infrastructure) and "the researcher's job-scoped PDF tools
    // retain their own independent boundary" (needs a real PDF extractor).
    // SKIPPED: the whole "settings parsing and UI" group (server/UI layer).

    // ─── test doubles ────────────────────────────────────────────────────────

    private val fauxModel: LlmModel = object : LlmModel {
        override val id = "faux"
        override val provider = "faux"
        override val reasoning = false
        override val input = listOf("text", "image")
        override val contextWindow: Long? = 128_000L
        override val maxTokens: Long? = 4_096L
        override val supportedThinkingLevels: List<ThinkingLevel> = emptyList()
        override val cost: ModelCost? = null
    }

    private class CountingChatStore : FakeChatStore() {
        var snapshots: Int = 0
            private set

        override fun saveImageSnapshot(id: String, snapshotId: String, image: ImageSnapshot) {
            snapshots++
        }
    }

    private class CountingJobStore : JobStore {
        var created: Int = 0
            private set

        override fun createJob(init: CreateJobInit): JobRecord {
            created++
            throw IllegalStateException("must not create a refused job")
        }

        override fun getJob(id: String): JobRecord? = null
        override fun updateJob(id: String, patch: JobPatch): JobRecord? = null
        override fun listJobs(chatId: String): List<JobRecord> = emptyList()
        override fun findJobByToolCallId(chatId: String, toolCallId: String): JobRecord? = null
        override fun deleteJobsForChat(chatId: String): Int = 0
    }
}
