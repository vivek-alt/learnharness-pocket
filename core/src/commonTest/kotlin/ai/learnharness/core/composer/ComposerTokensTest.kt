package ai.learnharness.core.composer

import ai.learnharness.core.citations.TutorCitation
import ai.learnharness.core.citations.serializeCitation
import ai.learnharness.core.filepath.quoteFilePath
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of `reference/tests/composer-tokens.test.ts`. */
class ComposerTokensTest {
    private fun cite(text: String): String = serializeCitation(
        TutorCitation(
            chatId = "c",
            messageId = "m",
            text = text,
            start = 0,
            end = text.length,
            prefix = "",
            suffix = "",
        ),
    )

    private fun kind(token: ComposerToken): String = when (token) {
        is ComposerToken.Text -> "text"
        is ComposerToken.PathToken -> "path"
        is ComposerToken.Citation -> "citation"
    }

    @Test
    fun isLosslessAcrossPathsCitationsAndUnicode() {
        val text = "\uD83D\uDE00 ${quoteFilePath("/a/b.md")}, ${cite("q")}${cite("r")}!"
        val parts = parseComposerTokens(text)

        assertEquals(text, parts.joinToString("") { it.text })
        assertEquals(listOf("text", "path", "text", "citation", "citation", "text"), parts.map(::kind))
        for (part in parts) assertEquals(part.text, text.substring(part.start, part.end))
    }

    @Test
    fun letsACitationWinOverAPathLookingSpanInsideIt() {
        assertEquals(listOf("citation"), parseComposerTokens(cite("`/etc/x`")).map(::kind))
    }

    @Test
    fun keepsMalformedCitationLinksAsEditableText() {
        assertEquals(
            listOf("text"),
            parseComposerTokens("[Tutor quote](lh-citation://v1/a/b?text=x)").map(::kind),
        )
    }

    @Test
    fun returnsNothingForEmptyTextLikeParseFilePaths() {
        assertEquals(emptyList(), parseComposerTokens(""))
    }
}
