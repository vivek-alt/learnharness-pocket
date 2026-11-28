package ai.learnharness.core.plugins.spi

import ai.learnharness.core.ports.InMemoryPluginStateStore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginHostTest {

    private fun plugin(
        id: String = "demo",
        name: String = "Demo",
        version: String = "1.0.0",
        apiVersion: Int = PLUGIN_API_VERSION,
        available: Boolean = true,
        capabilities: () -> List<PluginCapability> = { emptyList() },
    ): NativePlugin = object : NativePlugin {
        override val manifest = PluginManifest(
            id = id,
            name = name,
            version = version,
            description = "A demo package.",
            apiVersion = apiVersion,
        )
        override val available = available
        override fun capabilities(): List<PluginCapability> = capabilities()
    }

    private fun problemType(id: String = "drawing", tool: String = "drawing_problem") = PluginProblemType(
        id = id,
        label = "Drawing answer",
        toolName = tool,
        toolDescription = "Pose a drawing problem.",
        submissionKind = SubmissionKind.DRAWING,
    )

    private fun host(vararg plugins: NativePlugin, state: Map<String, Boolean> = emptyMap()) =
        PluginHost(plugins.toList(), InMemoryPluginStateStore(state))

    @Test
    fun nothingIsEnabledByDefault() {
        val host = host(plugin(capabilities = { listOf(problemType()) }))
        val entry = host.entries().single()

        assertFalse(entry.enabled, "a package nobody enabled must stay off")
        assertTrue(host.problemTypes().isEmpty())
        assertEquals("", host.guidanceFor(GuidanceAgent.PRACTICE))
    }

    @Test
    fun enablingPersistsAndPublishesTheContribution() {
        val state = InMemoryPluginStateStore()
        val host = PluginHost(listOf(plugin(capabilities = { listOf(problemType()) })), state)

        assertTrue(host.setEnabled("demo", true))

        assertEquals(mapOf("demo" to true), state.read())
        assertEquals(listOf("drawing"), host.problemTypes().map { it.second.id })
        assertNotNull(host.problemTypeForTool("drawing_problem"))
    }

    @Test
    fun aReservedIdIsRefusedWholePackageAndCannotBeEnabled() {
        val host = host(plugin(id = "flashcards", capabilities = { listOf(problemType()) }))

        val entry = host.entries().single()
        assertTrue(entry.error!!.contains("reserved"), entry.error!!)
        assertTrue(entry.problemTypes.isEmpty(), "a refused package contributes nothing")
        assertFalse(host.setEnabled("flashcards", true))
    }

    @Test
    fun aThrowingCapabilityRegistrationRefusesThePackageWithoutCrashing() {
        val host = host(plugin(capabilities = { throw IllegalStateException("boom") }))

        val entry = host.entries().single()
        assertTrue(entry.error!!.contains("boom"), entry.error!!)
        assertTrue(host.problemTypes().isEmpty())
    }

    @Test
    fun collidingToolNamesAreRefusedNotSilentlyOverwritten() {
        val first = plugin(id = "alpha", name = "Alpha", capabilities = { listOf(problemType(id = "a", tool = "shared_tool")) })
        val second = plugin(id = "beta", name = "Beta", capabilities = { listOf(problemType(id = "b", tool = "shared_tool")) })

        val host = host(first, second)
        val entries = host.entries().associateBy { it.manifest.id }

        assertNull(entries.getValue("alpha").error)
        assertTrue(entries.getValue("beta").error!!.contains("already taken"), entries.getValue("beta").error!!)
        host.setEnabled("alpha", true)
        assertEquals(listOf("shared_tool"), host.problemTypes().map { it.second.toolName })
    }

    @Test
    fun duplicatePackageIdsRefuseTheSecondPackage() {
        val host = host(
            plugin(id = "demo", name = "First"),
            plugin(id = "demo", name = "Second"),
        )

        val errors = host.entries().filter { it.error != null }
        assertEquals(1, errors.size)
        assertTrue(errors.single().error!!.contains("already used"), errors.single().error!!)
    }

    @Test
    fun badManifestsAreNamedPrecisely() {
        val cases = listOf(
            plugin(id = "Demo") to "lowercase slug",
            plugin(version = "1.0") to "x.y.z",
            plugin(apiVersion = 2) to "speaks 1",
        )
        for ((pkg, expected) in cases) {
            val entry = host(pkg).entries().single()
            assertTrue(entry.error!!.contains(expected), "${entry.error} should mention $expected")
        }
    }

    @Test
    fun declaredButUnavailablePackagesCannotBeEnabled() {
        val state = InMemoryPluginStateStore()
        val host = PluginHost(listOf(plugin(id = "demo", available = false)), state)

        val entry = host.entries().single()
        assertEquals("not implemented in this build", entry.contributionSummary())
        assertFalse(host.setEnabled("demo", true))
        assertEquals(emptyMap(), state.read(), "a refused enable must not be persisted")
    }

    @Test
    fun aThirdPartyPackageCannotClaimACoreIdButTheCorePackageCan() {
        // Untrusted claim: refused.
        val squatter = host(plugin(id = "drawing", name = "Not the real one"))
        assertTrue(squatter.entries().single().error!!.contains("reserved"))

        // The app's own package owns its id and admits normally.
        val core = host(DrawingPadPlugin)
        assertNull(core.entries().single().error)
    }

    @Test
    fun guidanceIsAppendedInPluginIdOrderAndOnlyWhenEnabled() {
        val state = InMemoryPluginStateStore(mapOf("beta" to true, "alpha" to true))
        val host = PluginHost(
            listOf(
                plugin(id = "beta", name = "Beta", capabilities = { listOf(PluginGuidance(GuidanceAgent.PRACTICE, "beta text")) }),
                plugin(id = "alpha", name = "Alpha", capabilities = { listOf(PluginGuidance(GuidanceAgent.PRACTICE, "alpha text")) }),
            ),
            state,
        )

        assertEquals("alpha text\n\nbeta text", host.guidanceFor(GuidanceAgent.PRACTICE))
        assertEquals("", host.guidanceFor(GuidanceAgent.TEACHER))

        host.setEnabled("alpha", false)
        assertEquals("beta text", host.guidanceFor(GuidanceAgent.PRACTICE))
    }

    @Test
    fun drawingPadShipsWithItsTypeAndGuidance() {
        val host = PluginHost(listOf(DrawingPadPlugin), InMemoryPluginStateStore(mapOf("drawing" to true)))

        val (entry, type) = host.problemTypeForTool("drawing_problem")!!
        assertEquals("drawing", entry.manifest.id)
        assertEquals(SubmissionKind.DRAWING, type.submissionKind)
        assertTrue(host.guidanceFor(GuidanceAgent.PRACTICE).contains("drawing_problem"))
    }

    @Test
    fun drawingValidationIsHonestAndProcessingReturnsObservations() {
        val type = DrawingPadPlugin.problemType
        val input = ProblemInput(
            chatId = "c1",
            statement = "Draw the free-body diagram.",
            mode = "composition",
            modelSolution = "Weight down, normal up.",
            payload = null,
        )

        assertEquals(emptyList(), type.validateProblem(input))
        assertTrue(type.validateProblem(input.copy(modelSolution = "")).isNotEmpty())
        assertTrue(type.validateSubmission(ProblemSubmission("c1", "p1", 1, input, "", 0)).isNotEmpty())
        assertEquals(emptyList(), type.validateSubmission(ProblemSubmission("c1", "p1", 1, input, "see sketch", 1)))

        val observations = type.processSubmission!!(ProblemSubmission("c1", "p1", 1, input, "see sketch", 2))
        assertEquals(buildJsonObject { put("images", 2); put("noteLength", 10) }, observations)
    }
}
