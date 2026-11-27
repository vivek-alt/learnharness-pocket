package ai.learnharness.core.composer

import ai.learnharness.core.citations.TutorCitation
import ai.learnharness.core.citations.collectCitations
import ai.learnharness.core.filepath.FilePathPart
import ai.learnharness.core.filepath.parseFilePaths

/**
 * A lossless projection of learner text into the composer's atomic tokens:
 * quoted file paths and tutor citations. A citation wins over anything that
 * looks like a path inside its link. Port of src/core/composer-tokens.ts.
 */
sealed interface ComposerToken {
    val text: String
    val start: Int
    val end: Int

    data class Text(override val text: String, override val start: Int, override val end: Int) : ComposerToken

    data class PathToken(
        override val text: String,
        val path: String,
        override val start: Int,
        override val end: Int,
    ) : ComposerToken

    data class Citation(
        override val text: String,
        val citation: TutorCitation,
        override val start: Int,
        override val end: Int,
    ) : ComposerToken
}

fun parseComposerTokens(text: String): List<ComposerToken> {
    val tokens = mutableListOf<ComposerToken>()
    var cursor = 0

    fun gap(end: Int) {
        if (end <= cursor) return
        for (part in parseFilePaths(text.substring(cursor, end))) {
            when (part) {
                is FilePathPart.Text -> tokens.add(
                    ComposerToken.Text(part.text, part.start + cursor, part.end + cursor),
                )
                is FilePathPart.PathRef -> tokens.add(
                    ComposerToken.PathToken(
                        text = part.text,
                        path = part.path,
                        start = part.start + cursor,
                        end = part.end + cursor,
                    ),
                )
            }
        }
    }

    for (occurrence in collectCitations(text)) {
        gap(occurrence.start)
        tokens.add(
            ComposerToken.Citation(
                text = occurrence.source,
                citation = occurrence.citation,
                start = occurrence.start,
                end = occurrence.end,
            ),
        )
        cursor = occurrence.end
    }
    gap(text.length)
    return tokens
}
