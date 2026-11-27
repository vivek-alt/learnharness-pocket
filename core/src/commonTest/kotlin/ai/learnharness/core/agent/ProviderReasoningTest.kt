package ai.learnharness.core.agent

import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.agent.providers.GeminiProvider
import ai.learnharness.core.agent.providers.OpenAiCompatibleProvider
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhThinkingBlock
import ai.learnharness.core.net.Net
import ai.learnharness.core.net.StreamingHttpClient
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Live-reasoning assembly: the provider adapters turn streaming reasoning
 * deltas into persisted [LhThinkingBlock]s. Pins the wire-field mappings, the
 * reasoning/text ordering, signature stamping, multi-chunk accumulation, and
 * that private reasoning never reaches the live visible-text sink.
 */
class ProviderReasoningTest {

    /** An SSE transport that replays a fixed frame list and records the URL. */
    private class ReplayHttp(
        private val events: List<String>,
        private val status: Int = 200,
    ) : StreamingHttpClient {
        val urls: MutableList<String> = mutableListOf()

        override suspend fun postSse(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            onData: suspend (data: String) -> Unit,
        ): Int {
            urls.add(url)
            for (event in events) onData(event)
            return status
        }
    }

    private lateinit var savedStreaming: StreamingHttpClient

    @BeforeTest
    fun saveTransport() {
        savedStreaming = Net.streaming
    }

    @AfterTest
    fun restoreTransport() {
        Net.streaming = savedStreaming
    }

    private fun context() = LlmRequestContext(systemPrompt = "sys", messages = emptyList(), tools = emptyList())

    private fun openAiModel() = ProviderModel(id = "reasoner", provider = "openrouter")

    private fun geminiModel() = ProviderModel(id = "gemini-2.5-flash", provider = "google")

    private fun openAi(frames: List<String>): Pair<List<LhContentBlock>, List<String>> = runBlocking {
        Net.install(ReplayHttp(frames))
        val deltas = mutableListOf<String>()
        val output = OpenAiCompatibleProvider(
            baseUrl = "https://example.test/v1",
            providerId = "openrouter",
        ).streamFunction().generate(openAiModel(), context(), StreamOptions()) { deltas.add(it) }
        output.content to deltas
    }

    private fun gemini(frames: List<String>): Pair<List<LhContentBlock>, List<String>> = runBlocking {
        Net.install(ReplayHttp(frames))
        val deltas = mutableListOf<String>()
        val output = GeminiProvider(apiKey = "test-key", providerId = "google")
            .streamFunction().generate(geminiModel(), context(), StreamOptions()) { deltas.add(it) }
        output.content to deltas
    }

    @Test
    fun openAiReasoningContentAccumulatesInStreamOrderAndNeverLeaksIntoDeltas() {
        val (content, deltas) = openAi(
            listOf(
                """{"choices":[{"delta":{"reasoning_content":"Let me "}}]}""",
                """{"choices":[{"delta":{"reasoning_content":"think."}}]}""",
                """{"choices":[{"delta":{"content":"The "}}]}""",
                """{"choices":[{"delta":{"content":"answer."}}]}""",
                // GLM-style trailing reasoning after the visible answer.
                """{"choices":[{"delta":{"reasoning_content":"Trailing scratch."}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"stop"}],""" +
                    """"usage":{"prompt_tokens":9,"completion_tokens":4,"total_tokens":13,""" +
                    """"completion_tokens_details":{"reasoning_tokens":3}}}""",
            ),
        )

        assertEquals(
            listOf(
                LhThinkingBlock(thinking = "Let me think."),
                LhTextBlock("The answer."),
                LhThinkingBlock(thinking = "Trailing scratch."),
            ),
            content,
            "reasoning and visible text keep their relative arrival order",
        )
        assertEquals(listOf("The ", "answer."), deltas, "reasoning never reaches the live text sink")
    }

    @Test
    fun openAiReasoningMirrorInReasoningDetailsDoesNotDoubleTheText() {
        val (content, _) = openAi(
            listOf(
                """{"choices":[{"delta":{"reasoning":"Step 1","reasoning_details":[""" +
                    """{"type":"reasoning.text","text":"Step 1","signature":"sig-1"}]}}]}""",
                // OpenRouter repeats the same signature on every following chunk.
                """{"choices":[{"delta":{"reasoning":" + Step 2","reasoning_details":[""" +
                    """{"type":"reasoning.text","text":" + Step 2","signature":"sig-1"}]}}]}""",
                """{"choices":[{"delta":{"content":"Done"}}]}""",
            ),
        )

        assertEquals(
            listOf(
                LhThinkingBlock(thinking = "Step 1 + Step 2", thinkingSignature = "sig-1"),
                LhTextBlock("Done"),
            ),
            content,
            "the mirrored reasoning_details body is not appended twice and the signature lands once",
        )
    }

    @Test
    fun openAiReasoningDetailsSupplyTextOnlyWhenNoPlainReasoningFieldExists() {
        val (content, _) = openAi(
            listOf(
                """{"choices":[{"delta":{"reasoning_details":[""" +
                    """{"type":"reasoning.text","text":"Only details"}]}}]}""",
                // Encrypted details carry an opaque signature, not prose.
                """{"choices":[{"delta":{"reasoning_details":[""" +
                    """{"type":"reasoning.encrypted","data":"opaque-blob"}]}}]}""",
                """{"choices":[{"delta":{"content":"Answer"}}]}""",
            ),
        )

        assertEquals(
            listOf(
                LhThinkingBlock(thinking = "Only details", thinkingSignature = "opaque-blob"),
                LhTextBlock("Answer"),
            ),
            content,
            "an encrypted signature stamps the reasoning block without inventing text",
        )
    }

    @Test
    fun openAiEncryptedOnlyReasoningBecomesARedactedSignatureBlock() {
        val (content, _) = openAi(
            listOf(
                """{"choices":[{"delta":{"reasoning_details":[""" +
                    """{"type":"reasoning.encrypted","data":"encrypted-only"}]}}]}""",
                """{"choices":[{"delta":{"content":"Answer"}}]}""",
            ),
        )

        assertEquals(
            listOf(
                LhThinkingBlock(thinking = "", thinkingSignature = "encrypted-only", redacted = true),
                LhTextBlock("Answer"),
            ),
            content,
        )
    }

    @Test
    fun openAiSummariesAreNotTreatedAsRawReasoningText() {
        val (content, _) = openAi(
            listOf(
                """{"choices":[{"delta":{"reasoning_details":[""" +
                    """{"type":"reasoning.summary","summary":"a condensed aside"}]}}]}""",
                """{"choices":[{"delta":{"content":"Answer"}}]}""",
            ),
        )

        assertEquals(listOf<LhContentBlock>(LhTextBlock("Answer")), content)
    }

    @Test
    fun openAiAcceptsTheThinkingAliasAndADeltaLevelSignature() {
        val (content, _) = openAi(
            listOf(
                """{"choices":[{"delta":{"thinking":"Hmm,","thinkingSignature":"ts-1"}}]}""",
                """{"choices":[{"delta":{"thinking":" go on."}}]}""",
                """{"choices":[{"delta":{"content":"Answer"}}]}""",
            ),
        )

        assertEquals(
            listOf(
                LhThinkingBlock(thinking = "Hmm, go on.", thinkingSignature = "ts-1"),
                LhTextBlock("Answer"),
            ),
            content,
        )
    }

    @Test
    fun openAiUsesOnlyOneReasoningSpellingPerDelta() {
        val (content, _) = openAi(
            listOf(
                // A provider echoing the same text in several fields must not
                // triple it; the fixed priority picks reasoning_content first.
                """{"choices":[{"delta":{"reasoning_content":"A","reasoning":"B","thinking":"C"}}]}""",
                """{"choices":[{"delta":{"content":"Answer"}}]}""",
            ),
        )

        assertEquals(
            listOf(LhThinkingBlock(thinking = "A"), LhTextBlock("Answer")),
            content,
        )
    }

    @Test
    fun geminiThoughtPartsAccumulateWithTheirSignatureAndStayOutOfVisibleText() {
        val (content, deltas) = gemini(
            listOf(
                """{"candidates":[{"content":{"parts":[{"text":"Plan ","thought":true}]}}]}""",
                """{"candidates":[{"content":{"parts":[""" +
                    """{"text":"more.","thought":true,"thoughtSignature":"gem-sig"},""" +
                    """{"text":"Visible "}]}}]}""",
                """{"candidates":[{"content":{"parts":[{"text":"answer."}]},"finishReason":"STOP"}]}""",
            ),
        )

        assertEquals(
            listOf(
                LhThinkingBlock(thinking = "Plan more.", thinkingSignature = "gem-sig"),
                LhTextBlock("Visible answer."),
            ),
            content,
        )
        assertEquals(listOf("Visible ", "answer."), deltas, "thought parts are not visible deltas")
    }

    @Test
    fun geminiTrailingThoughtKeepsItsStreamOrderAfterVisibleText() {
        val (content, deltas) = gemini(
            listOf(
                """{"candidates":[{"content":{"parts":[{"text":"Answer"}]}}]}""",
                """{"candidates":[{"content":{"parts":[{"text":"why","thought":true}]}}]}""",
            ),
        )

        assertEquals(
            listOf(LhTextBlock("Answer"), LhThinkingBlock(thinking = "why")),
            content,
            "a trailing thought is a separate block, not merged into the answer",
        )
        assertEquals(listOf("Answer"), deltas)
    }

    @Test
    fun geminiSignatureOnlyThoughtPartBecomesARedactedBlock() {
        val (content, _) = gemini(
            listOf(
                """{"candidates":[{"content":{"parts":[""" +
                    """{"thought":true,"thoughtSignature":"only-sig"}]}}]}""",
                """{"candidates":[{"content":{"parts":[{"text":"Answer"}]}}]}""",
            ),
        )

        assertEquals(
            listOf(
                LhThinkingBlock(thinking = "", thinkingSignature = "only-sig", redacted = true),
                LhTextBlock("Answer"),
            ),
            content,
        )
    }

    @Test
    fun geminiNonStringThoughtFlagsOrSignaturesAreIgnored() {
        val (content, _) = gemini(
            listOf(
                // `thought` must be the boolean true, and a non-string
                // signature is not replay state.
                """{"candidates":[{"content":{"parts":[""" +
                    """{"text":"not private","thought":"true","thoughtSignature":42}]}}]}""",
            ),
        )

        assertEquals(listOf<LhContentBlock>(LhTextBlock("not private")), content)
        assertTrue(content.none { it is LhThinkingBlock })
    }
}
