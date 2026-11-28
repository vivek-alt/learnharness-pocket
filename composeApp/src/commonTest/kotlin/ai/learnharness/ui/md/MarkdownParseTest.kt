package ai.learnharness.ui.md

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MarkdownParseTest {

    private fun blocks(md: String) = parseMarkdown(md)

    @Test
    fun headingsParseByLevel() {
        val parsed = blocks("# One\n\n### Three")
        assertEquals(2, parsed.size)
        assertEquals(1, assertIs<MdBlock.Heading>(parsed[0]).level)
        assertEquals(3, assertIs<MdBlock.Heading>(parsed[1]).level)
        assertEquals("One", plainText(assertIs<MdBlock.Heading>(parsed[0]).inlines))
    }

    @Test
    fun inlineEmphasisCodeMathAndLinks() {
        val parsed = blocks("Use **strong**, *soft*, `code`, \$x^2\$, and [docs](https://example.com).")
        val paragraph = assertIs<MdBlock.Paragraph>(parsed.single())
        val kinds = paragraph.inlines.map { it::class.simpleName }
        assertTrue("Bold" in kinds, "bold missing: $kinds")
        assertTrue("Italic" in kinds, "italic missing: $kinds")
        assertTrue("Code" in kinds, "code missing: $kinds")
        assertTrue("Math" in kinds, "math missing: $kinds")
        assertTrue("Link" in kinds, "link missing: $kinds")
        val link = paragraph.inlines.filterIsInstance<MdSpan.Link>().single()
        assertEquals("https://example.com", link.url)
    }

    @Test
    fun underscoreInsideWordIsNotEmphasis() {
        val paragraph = assertIs<MdBlock.Paragraph>(blocks("call snake_case_name here").single())
        assertEquals("call snake_case_name here", plainText(paragraph.inlines))
    }

    @Test
    fun escapedAsterisksStayLiteral() {
        val paragraph = assertIs<MdBlock.Paragraph>(blocks("2 \\* 3 \\* 4").single())
        assertEquals("2 * 3 * 4", plainText(paragraph.inlines))
    }

    @Test
    fun fencedCodeKeepsDollarAndBacktickContent() {
        val parsed = blocks("```kotlin\nval price = \"\$5\"\n// `inline`\n```")
        val code = assertIs<MdBlock.Code>(parsed.single())
        assertEquals("kotlin", code.info)
        assertTrue(code.source.contains("\$5"))
        assertTrue(code.source.contains("`inline`"))
    }

    @Test
    fun nestedListsCarryLevelsAndOrderedStart() {
        val bullet = blocks("- one\n  - nested\n- two")
        val list = assertIs<MdBlock.ListBlock>(bullet.single())
        assertEquals(false, list.ordered)
        assertEquals(listOf(0, 1, 0), list.items.map { it.level })

        val ordered = assertIs<MdBlock.ListBlock>(blocks("3. third\n4. fourth").single())
        assertTrue(ordered.ordered)
        assertEquals(3, ordered.start)
        assertEquals(listOf(3, 4), ordered.items.map { it.number })
    }

    @Test
    fun tableParsesHeaderRowsAndAlignment() {
        val parsed = blocks("| Left | Centre | Right |\n| :--- | :---: | ---: |\n| a | b | c |\n| d | e | f |")
        val table = assertIs<MdBlock.Table>(parsed.single())
        assertEquals(3, table.header.size)
        assertEquals(listOf(MdAlign.LEFT, MdAlign.CENTER, MdAlign.RIGHT), table.align)
        assertEquals(2, table.rows.size)
        assertEquals("c", plainText(table.rows[0][2]))
    }

    @Test
    fun blockquoteKeepsInnerParagraphs() {
        val parsed = blocks("> quoted **text**\n> second line")
        val quote = assertIs<MdBlock.Quote>(parsed.single())
        val paragraph = assertIs<MdBlock.Paragraph>(quote.blocks.single())
        assertEquals("quoted text\nsecond line", plainText(paragraph.inlines))
    }

    @Test
    fun ruleAndDisplayMath() {
        val parsed = blocks("---\n\n$$\n\\int_0^1 x\\,dx\n$$")
        assertEquals(2, parsed.size)
        assertIs<MdBlock.Rule>(parsed[0])
        val math = assertIs<MdBlock.Math>(parsed[1])
        assertTrue(math.tex.contains("\\int"))
    }

    @Test
    fun singleLineDollarMathBlock() {
        val parsed = blocks("\$\$E = mc^2\$\$")
        assertEquals("E = mc^2", assertIs<MdBlock.Math>(parsed.single()).tex)
    }

    @Test
    fun legacyParenMathNormalisesToDollarMath() {
        val parsed = blocks("Inline \\(a+b\\) math")
        val paragraph = assertIs<MdBlock.Paragraph>(parsed.single())
        assertTrue(paragraph.inlines.any { it is MdSpan.Math }, "expected math span, got ${paragraph.inlines}")
    }

    @Test
    fun imageLineBecomesImageBlock() {
        val parsed = blocks("![alt text](https://example.com/a.png)")
        val image = assertIs<MdBlock.Image>(parsed.single())
        assertEquals("alt text", image.alt)
        assertEquals("https://example.com/a.png", image.src)
    }

    @Test
    fun emptyInputYieldsNoBlocks() {
        assertTrue(parseMarkdown("   \n\n").isEmpty())
    }

    @Test
    fun texFallbackReadsGreekFractionsScripts() {
        assertEquals("α + β", texToReadable("\\alpha + \\beta"))
        assertEquals("a⁄b", texToReadable("\\frac{a}{b}"))
        assertEquals("x²", texToReadable("x^2"))
        assertEquals("√(x)", texToReadable("\\sqrt{x}"))
        assertEquals("force", texToReadable("\\text{force}"))
        assertEquals("∑ xᵢ", texToReadable("\\sum x_i"))
        assertEquals("∫", texToReadable("\\int"))
    }

    @Test
    fun texFallbackNeverReturnsEmptyForContent() {
        listOf("\\unknowncommand", "{", "}", "\\frac", "^").forEach { input ->
            assertTrue(texToReadable(input).isNotEmpty(), "empty for $input")
        }
    }

    @Test
    fun plainTextFlattensEverySpanKind() {
        val paragraph = assertIs<MdBlock.Paragraph>(
            blocks("**bold** *it* `c` \$m\$ [l](u) ~~s~~").single(),
        )
        assertEquals("bold it c m l s", plainText(paragraph.inlines))
    }
}
