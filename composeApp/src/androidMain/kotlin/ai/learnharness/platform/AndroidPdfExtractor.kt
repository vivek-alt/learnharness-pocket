package ai.learnharness.platform

import android.content.Context
import ai.learnharness.core.agent.tools.PdfExtractor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The Android implementation of the pure `Pdfs` seam: PDF bytes →
 * page-marked Markdown.
 *
 * The contract mirrors the reference server's pdfjs + pdf-markdown path:
 * every page is prefixed with `--- Page N ---`, which the research and
 * notes-import tooling already parses. PdfBox-Android is a local, offline
 * parser — no upload, no server.
 */
class AndroidPdfExtractor(context: Context) : PdfExtractor {
    init {
        // Must run before any PDDocument.load; safe to call repeatedly.
        PDFBoxResourceLoader.init(context.applicationContext)
    }

    override suspend fun toMarkdown(bytes: ByteArray): String = withContext(Dispatchers.IO) {
        val document = PDDocument.load(bytes)
        try {
            val stripper = PDFTextStripper()
            val pages = buildList {
                for (page in 1..document.numberOfPages) {
                    stripper.startPage = page
                    stripper.endPage = page
                    val text = stripper.getText(document).trim()
                    add("--- Page $page ---\n$text")
                }
            }
            pages.joinToString("\n")
        } finally {
            document.close()
        }
    }
}
