package ai.learnharness.core.filepath

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Port of `reference/tests/file-paths.test.ts`: rooted-path recognition,
 * `quoteFilePath`, `parseFilePaths`, directory references, and display labels.
 * All groups are pure (no filesystem, no UI).
 */
class FilePathsTest {
    private fun paths(text: String): List<String> =
        parseFilePaths(text).filterIsInstance<FilePathPart.PathRef>().map { it.path }

    private fun assertLossless(text: String) {
        val parts = parseFilePaths(text)
        assertEquals(text, parts.map { it.text }.joinToString(""))
        var offset = 0
        for (part in parts) {
            assertEquals(offset, part.start)
            assertEquals(part.text, text.substring(part.start, part.end))
            offset = part.end
        }
        assertEquals(text.length, offset)
    }

    // ─── plain-text file path tokens ───────────────────────────────────────

    @Test
    fun returnsTypedTokensWithExactOriginalTextAndUtf16Offsets() {
        val text = "📚 Read `/tmp/my notes.pdf` now."
        assertEquals(
            listOf<FilePathPart>(
                FilePathPart.Text("📚 Read ", 0, 8),
                FilePathPart.PathRef("`/tmp/my notes.pdf`", "/tmp/my notes.pdf", 8, 27),
                FilePathPart.Text(" now.", 27, 32),
            ),
            parseFilePaths(text),
        )
        assertEquals(emptyList<FilePathPart>(), parseFilePaths(""))
    }

    @Test
    fun acceptsRootedPosixDriveUncAndHomePathsWithoutFilesystemAccess() {
        for (path in listOf(
            "/tmp/notes.pdf", "/", "/does not exist/α ∂ 🧠.pdf", "//volume/file",
            "C:\\Users\\Learner\\My notes.pdf", "d:/notes/測度.md", "C:\\",
            "\\\\server\\share\\nested folder\\notes.pdf", "\\\\server\\share", "\\\\server/share/file.txt",
            "~/Documents/notes.pdf", "~/", "/tmp/a\\b.txt", "/tmp/<>&\"'[]()#?!;:\$*=|.txt",
        )) {
            val quoted = quoteFilePath(path)
            assertEquals(listOf(path), paths(quoted), path)
            assertLossless(quoted)
        }
    }

    @Test
    fun recognizesManualAndPastedQuotedPathsAnywhereIncludingAdjacentProse() {
        val text = "word`/a`word (`~/b`) [`C:/c`](x) <`/d`> /not/quoted"
        assertEquals(listOf("/a", "~/b", "C:/c", "/d"), paths(text))
        assertLossless(text)
    }

    @Test
    fun doesNotReinterpretOrdinaryProseRelativePathsUrlsOrCode() {
        for (text in listOf(
            "Read /tmp/file.pdf and ~/notes", "`hello world`", "`a + b`", "`notes.pdf`", "`./notes.pdf`",
            "`../notes.pdf`", "`C:notes.pdf`", "`~someone/notes.pdf`", "`file:///tmp/notes.pdf`",
            "`https://example.test/a.pdf`", "`\\notes.pdf`", "`\\\\server`", "`const p = '/a';`",
            "` /leading space`", "``code `/a` here``", "```\n/a\n```", "```\n`/a`\n```",
        )) {
            assertEquals(emptyList(), paths(text), text)
            assertLossless(text)
        }
    }

    @Test
    fun matchesCompleteEqualDelimiterRunsNeverTheirPartialBoundaries() {
        for (text in listOf("`/a", "``/a`", "`/a``", "```/a``")) {
            assertEquals(emptyList(), paths(text), text)
            assertLossless(text)
        }
        // Other-width runs are legal filename characters, not partial closers.
        assertEquals(listOf("/a```/b"), paths("``/a```/b``"))
        assertEquals(listOf("/a``/b"), paths("`/a``/b`"))
        assertEquals(listOf("/a"), paths("``not code closed? `/a`"))
        assertEquals(listOf("/a"), paths("```/a```"))
    }

    @Test
    fun preservesBackticksWithVariableDelimitersAndOneSpacePadding() {
        assertEquals("``/tmp/a`b.txt``", quoteFilePath("/tmp/a`b.txt"))
        assertEquals("`` /tmp/a` ``", quoteFilePath("/tmp/a`"))
        assertEquals("```` /tmp/a``` ````", quoteFilePath("/tmp/a```"))
        for (path in listOf("/tmp/a`", "/tmp/a``b`", "/tmp/`/```/``", "/tmp/a `", "/tmp/a  ", "/tmp/ ")) {
            val text = "before ${quoteFilePath(path)} after"
            assertEquals(listOf(path), paths(text), path)
            assertLossless(text)
        }
        assertEquals(listOf("/tmp/a`"), paths("`` /tmp/a` ``"))
        assertEquals(listOf("/tmp/a "), paths("` /tmp/a  `"))
        assertEquals(emptyList(), paths("`  /tmp/a  `"), "strip one padding space only")
    }

    @Test
    fun rejectsAllC0C1ControlsMultilinePathsAndUnicodeLineSeparators() {
        val controls = (0..31).map { it.toChar() } +
            (127..159).map { it.toChar() } +
            listOf('\u2028', '\u2029')
        for (control in controls) {
            val path = "/tmp/a${control}b.pdf"
            assertEquals(emptyList(), paths("`$path`"), "control U+${control.code.toString(16)}")
            assertFailsWith<IllegalArgumentException> { quoteFilePath(path) }
        }
        for (path in listOf("", "relative", "file:///tmp/a", "C:a", "\\\\server")) {
            assertFailsWith<IllegalArgumentException> { quoteFilePath(path) }
        }
    }

    @Test
    fun roundTripsManyCombinationsOfLegalFilenamePunctuationAndWhitespace() {
        for (piece in listOf("`", "``", " ``` ", " ", "  ", "<script>", "[link](x)", "a\\b", "Ω📚")) {
            for (suffix in listOf("", "`", "``", " ", ".pdf")) {
                val path = "/tmp/$piece$suffix"
                val quoted = quoteFilePath(path)
                assertEquals(listOf(path), paths(quoted), path)
                assertLossless(quoted)
            }
        }
    }

    // ─── known-directory path references ───────────────────────────────────

    @Test
    fun appendsOnlyAPlatformAppropriateSeparatorAndLeavesExistingRootsAndSeparatorsAlone() {
        for ((original, expected) in listOf(
            "/course/notes" to "/course/notes/",
            "/course/folder.pdf" to "/course/folder.pdf/",
            "/course/has`tick" to "/course/has`tick/",
            "/POSIX-name\\" to "/POSIX-name\\/",
            "~/notes" to "~/notes/",
            "/" to "/",
            "~/" to "~/",
            "C:\\notes" to "C:\\notes\\",
            "C:\\" to "C:\\",
            "C:/" to "C:/",
            "\\\\server\\share" to "\\\\server\\share\\",
            "\\\\server\\share\\" to "\\\\server\\share\\",
        )) {
            val marked = directoryReferencePath(original)
            assertEquals(expected, marked)
            assertEquals(true, isDirectoryReference(marked))
            // JSON stringify/parse is identity on a plain string, so the durable
            // marker survives ordinary text storage/copy/reload unchanged.
            val saved = quoteFilePath(marked)
            assertEquals(listOf(marked), paths(saved))
            assertLossless(saved)
        }
    }

    @Test
    fun neverInfersDirectoryTypeFromAnExtensionlessNameOrALiteralPosixBackslash() {
        for (path in listOf(
            "/course/README", "/historical/folder", "/POSIX-name\\", "C:\\unmarked", "\\\\server\\share",
        )) {
            assertFalse(isDirectoryReference(path), path)
        }
        for (invalid in listOf("relative", "", "file:///a", "C:relative", "/a\nb")) {
            assertFailsWith<IllegalArgumentException> { directoryReferencePath(invalid) }
        }
    }

    // ─── filePathLabel ─────────────────────────────────────────────────────

    @Test
    fun extractsBasenamesForEachPlatformWithoutNormalizingThePath() {
        for ((path, label) in listOf(
            "/tmp/a.pdf" to "a.pdf",
            "~/測度 theory.md" to "測度 theory.md",
            "C:\\Users\\a.pdf" to "a.pdf",
            "C:/Users/a.pdf" to "a.pdf",
            "\\\\server\\share\\a.pdf" to "a.pdf",
            "/tmp/a\\b.txt" to "a\\b.txt",
            "/tmp/folder/" to "folder",
            "/" to "/",
            "~/" to "~/",
            "C:\\" to "C:\\",
            "/tmp/a`b" to "a`b",
        )) {
            assertEquals(label, filePathLabel(path))
        }
    }
}
