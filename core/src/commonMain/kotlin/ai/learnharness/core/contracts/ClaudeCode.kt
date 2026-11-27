package ai.learnharness.core.contracts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Port of src/core/contracts/claude-code.ts. */
const val CLAUDE_CODE_PROVIDER = "claude-code"

/** Installation/version only. Never an authentication, quota, or billing verdict. */
@Serializable
data class ClaudeCodeStatus(
    val state: ClaudeCodeStatusState,
    val version: String?,
    val minimumVersion: String,
)

@Serializable
enum class ClaudeCodeStatusState {
    @SerialName("not-found") NOT_FOUND,
    @SerialName("meets-minimum") MEETS_MINIMUM,
    @SerialName("update-required") UPDATE_REQUIRED,
    @SerialName("version-unchecked") VERSION_UNCHECKED,
}

/**
 * --permission-prompts none was added in 2.1.259. This is not an official
 * minimum-version/stability contract for claudecode/toolUseId; admission fails closed.
 */
const val CLAUDE_CODE_MINIMUM_VERSION = "2.1.259"
