package ai.learnharness.core.plugins.spi

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The plugins that ship compiled into the app — the port of the desktop's
 * `core-plugins.json` catalog (Flashcards, Coding Questions, Drawing Pad,
 * Rich Code Blocks), reduced to what a phone can honour today.
 *
 * Only the drawing pad is fully wired in this slice: it contributes a practice
 * problem type plus the prose that tells the practice tutor how to use it. The
 * others are declared so their ids stay reserved and the settings screen can
 * say plainly that they are not implemented yet — a visible "not yet" beats a
 * silent absence.
 */
object BuiltinPlugins {
    fun all(): List<NativePlugin> = listOf(
        DrawingPadPlugin,
        FlashcardsPlugin,
        CodingQuestionsPlugin,
        RichCodeBlocksPlugin,
    )
}

/**
 * Drawing answers: the learner sketches, the sketch travels as a submission
 * image, and the tutor reads it as part of the practice turn (the native
 * `ThinkingInput.images` channel already carries images to the model).
 */
object DrawingPadPlugin : NativePlugin {
    override val manifest = PluginManifest(
        id = "drawing",
        name = "Drawing pad",
        version = "1.0.0",
        description = "Answer a practice problem by sketching it. The sketch reaches the tutor as an image.",
    )

    override val coreOwned: Boolean get() = true

    val problemType = PluginProblemType(
        id = "drawing",
        label = "Drawing answer",
        contractVersion = 1,
        toolName = "drawing_problem",
        toolDescription = "Pose a practice problem the learner should answer with a sketch (diagrams, free-body drawings, geometry).",
        submissionKind = SubmissionKind.DRAWING,
        validateProblem = { input ->
            buildList {
                if (input.statement.isBlank()) add("a drawing problem needs a statement")
                if (input.modelSolution.isBlank()) add("a drawing problem needs a model solution")
            }
        },
        validateSubmission = { submission ->
            buildList {
                if (submission.imageCount == 0 && submission.text.isBlank()) {
                    add("draw something, or say what you see in words")
                }
            }
        },
        processSubmission = { submission ->
            // Observations, never a verdict: the tutor still concludes.
            buildJsonObject {
                put("images", submission.imageCount)
                put("noteLength", submission.text.trim().length)
            }
        },
    )

    override fun capabilities(): List<PluginCapability> = listOf(
        problemType,
        PluginGuidance(
            agent = GuidanceAgent.PRACTICE,
            text = "Drawing answers: when a problem is about shape, layout, force or proportion, pose it with " +
                "`drawing_problem` and ask for a sketch. Read the attached sketch before you conclude, and say " +
                "what the drawing shows — not only what it should have shown.",
        ),
    )
}

/** Declared, reserved, not implemented: flashcards (the review queue is ready). */
object FlashcardsPlugin : NativePlugin {
    override val manifest = PluginManifest(
        id = "flashcards",
        name = "Flashcards",
        version = "1.0.0",
        description = "Cards generated from a lesson, scheduled by the review queue.",
    )

    override val coreOwned: Boolean get() = true

    override val available: Boolean get() = false

    override fun capabilities(): List<PluginCapability> = emptyList()
}

/** Declared, reserved, not implemented: coding questions (needs execution or review). */
object CodingQuestionsPlugin : NativePlugin {
    override val manifest = PluginManifest(
        id = "coding",
        name = "Coding questions",
        version = "1.0.0",
        description = "Write code against a prompt; the tutor reviews it without executing it.",
    )

    override val coreOwned: Boolean get() = true

    override val available: Boolean get() = false

    override fun capabilities(): List<PluginCapability> = emptyList()
}

/** Declared, reserved, not implemented: rich code blocks (needs syntax highlighting). */
object RichCodeBlocksPlugin : NativePlugin {
    override val manifest = PluginManifest(
        id = "rich-code",
        name = "Rich code blocks",
        version = "1.0.0",
        description = "Highlighted code in lessons and answers.",
    )

    override val coreOwned: Boolean get() = true

    override val available: Boolean get() = false

    override fun capabilities(): List<PluginCapability> = emptyList()
}
