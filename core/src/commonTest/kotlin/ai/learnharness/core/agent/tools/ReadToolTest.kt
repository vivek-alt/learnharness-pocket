package ai.learnharness.core.agent.tools

import ai.learnharness.core.msg.LhImageBlock
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.support.FAKE_PNG_BYTES
import ai.learnharness.core.support.FakeFileSystem
import ai.learnharness.core.support.FakeImageProcessing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/read-tool.test.ts`.
 *
 * The read tool (sources v0) — a Node port of pi's read semantics:
 * truncation with continuation offsets, image mime detection, error paths.
 * Driven through the NATIVE AgentTool execute (Wave A, 2026-09-26): text
 * reads return the raw string as details (the record's tool part output
 * reads it); image reads return native pi content parts (text + image) with
 * null details (the output-less part until the record persists).
 *
 * PORT ADAPTATION: the reference writes real files under `os.tmpdir()` and
 * decodes a real 1×1 canvas PNG; the port drives the same behaviors over the
 * in-memory `FakeFileSystem` and the `ImageProcessing` seam fake. The
 * assertion set (verbatim copy, notices, part shapes) is unchanged.
 */
class ReadToolTest {
    private lateinit var fs: FakeFileSystem

    private val root = "/lh-read-test"
    private val home = "/lh-read-test/home"

    @BeforeTest
    fun setUp() {
        PathOps.windows = false
        PathOps.cwd = "/"
        fs = FakeFileSystem()
        Files.install(fs)
        SourcePaths.install(home = home, authFile = "/lh-read-test/auth.json")
        setFileAccessPolicy { FileAccessPolicy(restricted = false, folders = emptyList()) }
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

    private fun write(name: String, content: String): String {
        val file = PathOps.join(root, name)
        fs.writeFile(file, content)
        return file
    }

    /** Native execute → the raw string body (text reads ride details verbatim). */
    private suspend fun run(path: String, offset: Long? = null, limit: Long? = null): Pair<String, JsonElement?> {
        val args = buildJsonObject {
            put("path", path)
            if (offset != null) put("offset", offset)
            if (limit != null) put("limit", limit)
        }
        val result = readTool.execute("test", args)
        assertTrue(result.content.isNotEmpty())
        val first = result.content[0]
        assertTrue(first is LhTextBlock, "first content part is text")
        return (first as LhTextBlock).text to result.details
    }

    @Test
    fun readsASmallFileVerbatim() = runBlocking {
        val file = write("small.txt", "hello\nworld")
        val (text, details) = run(file)
        assertEquals("hello\nworld", text)
        assertEquals(
            JsonPrimitive("hello\nworld"),
            details,
            "the record part output carries the string verbatim",
        )
    }

    @Test
    fun resolvesRelativePathsAgainstTheLearnersHome() = runBlocking {
        // sources v1: the harness has no meaningful cwd — "find my notes" must
        // work from a bare relative path, so the home directory is the anchor
        // (fs-shared resolveSourcePath).
        val rel = "lh-read-rel-test.txt"
        fs.writeFile(PathOps.join(home, rel), "rel")
        assertEquals("rel", run(rel).first)
    }

    @Test
    fun honorsOffsetOneIndexedAndLimit() = runBlocking {
        val body = (1..30).joinToString("\n") { "line $it" }
        val file = write("thirty.txt", body)
        val out = run(file, offset = 10, limit = 3).first
        // pi parity: the explicit limit stopping short gets a remaining notice
        assertTrue(
            Regex("^line 10\nline 11\nline 12\n\n\\[18 more lines in file\\. Use offset=13 to continue\\.\\]$")
                .matches(out),
            out,
        )
    }

    @Test
    fun offsetBeyondEofIsAnErrorTheModelSees() = runBlocking {
        val file = write("tiny.txt", "one")
        val error = assertFailsWith<Exception> { run(file, offset = 99) }
        assertTrue(error.message.orEmpty().contains("beyond end of file"), error.message)
    }

    @Test
    fun aMissingFileThrowsPisErrorResultSemantics() = runBlocking {
        val error = assertFailsWith<Exception> { run(PathOps.join(root, "nope.txt")) }
        assertTrue(error.message.orEmpty().contains("ENOENT"), error.message)
    }

    @Test
    fun truncatesAt2000LinesWithAUseOffsetContinuationNotice() = runBlocking {
        val body = (1..3000).joinToString("\n") { "l$it" }
        val file = write("big.txt", body)
        val out = run(file).first
        assertTrue(
            Regex("Showing lines 1-2000 of 3000 \\(2000 line limit\\)").containsMatchIn(out),
            out,
        )
        assertTrue(Regex("Use offset=2001 to continue").containsMatchIn(out), out)
        assertTrue(!out.contains("l2001\n"), "line 2001 must not ride along")
    }

    @Test
    fun truncatesAt50KBWithTheSameContinuationNotice() = runBlocking {
        // 200 lines of ~400B = ~80KB total, under the line cap — byte cap fires
        val line = "x".repeat(400)
        val body = (1..200).joinToString("\n") { line }
        val file = write("wide.txt", body)
        val out = run(file).first
        assertTrue(
            Regex("50\\.0KB limit\\)\\. Use offset=\\d+ to continue\\.").containsMatchIn(out),
            out,
        )
        // and the truncation actually cut content
        assertTrue(out.length < 52_000, "the 50KB ceiling must cut the 80KB body")
    }

    @Test
    fun anExplicitLimitThatStopsShortGetsARemainingLinesNotice() = runBlocking {
        val body = (1..10).joinToString("\n") { "l$it" }
        val file = write("ten.txt", body)
        val out = run(file, limit = 4).first
        assertTrue(
            Regex("\\[6 more lines in file\\. Use offset=5 to continue\\.\\]").containsMatchIn(out),
            out,
        )
    }

    @Test
    fun returnsNativeTextAndImagePartsForImageFilesDetailsNull() = runBlocking {
        val file = PathOps.join(root, "dot.png")
        // Detection sniffs bytes and the platform processor decodes the image.
        fs.writeFile(file, FAKE_PNG_BYTES)
        val result = readTool.execute("test", buildJsonObject { put("path", file) })
        assertEquals(2, result.content.size)
        val textPart = result.content[0]
        val imagePart = result.content[1]
        assertTrue(textPart is LhTextBlock)
        assertTrue(
            Regex("Read image file \\[image/png\\]").containsMatchIn((textPart as LhTextBlock).text),
            textPart.text,
        )
        val image = imagePart as? LhImageBlock
        assertTrue(image != null, "second content part is an image")
        assertEquals("image/png", image.mediaType)
        assertTrue(
            Regex("^[A-Za-z0-9+/]+={0,2}$").matches(image.image),
            "base64 image data",
        )
        assertNull(result.details, "image reads keep the record part output-less")
    }

    @Test
    fun plainStringResultsMapToASingleTextPartParity() = runBlocking {
        val file = write("plain.txt", "body")
        val result = readTool.execute("test", buildJsonObject { put("path", file) })
        assertEquals(1, result.content.size)
        assertTrue(result.content[0] is LhTextBlock)
        assertEquals("body", (result.content[0] as LhTextBlock).text)
    }
}
