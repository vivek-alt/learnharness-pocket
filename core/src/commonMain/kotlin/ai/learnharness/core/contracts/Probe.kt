package ai.learnharness.core.contracts

import kotlinx.serialization.Serializable

/**
 * Probe-phase contracts (the probe→teach split). The prober concludes with
 * `probe_done` — a server-side tool whose INPUT is the learner assessment.
 * The first `probe_done` in the transcript is the probe→planning seam.
 */

/** One dependency strand the planned lesson will rest on. */
@Serializable
data class ProbeStrand(
    /** Name/description of the strand (e.g. "the derivative as a limit"). */
    val strand: String,
    /** Free-form: where the learner's edge sits on this strand. */
    val assessment: String,
)

/** The prober's read of the learner, carried by probe_done. */
@Serializable
data class ProbeAssessment(
    val strands: List<ProbeStrand> = emptyList(),
    /** Optional overall synthesis: the learner's apparent goal and edge. */
    val summary: String? = null,
)

/** probe_done tool input (the assessment the prober authors). */
@Serializable
data class ProbeDoneInput(
    val assessment: ProbeAssessment,
)

/**
 * Note: the reference derives the TypeBox schema (`probeDoneInputSchema`) from
 * a single source of truth and locks it to the interface. The Kotlin port
 * carries the shapes above; validation is enforced by the agent's argument
 * healing/validation layer (ported with tools.ts), not a schema DSL.
 */

/** probe_done tool output. */
@Serializable
data class ProbeDoneResult(
    val ok: Boolean,
    /** Refusal reason when ok === false (open question, already concluded). */
    val error: String? = null,
)

/** The probe_done ack's model-facing text (owner, context diet 2026-10-09). */
const val PROBE_DONE_ACK_TEXT =
    "Assessment recorded — it is shown to the learner now and the teacher plans from it. Say your closing sentence and end your turn; the teaching phase takes over from here."
