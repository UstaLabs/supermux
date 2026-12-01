// #169: "Import sessions": the conversations an agent already has on the machine (`GET /sessions/importable`) and
// importing the ones picked (`POST /sessions/import`). An import is always a copy, in the conversation's own folder;
// the original stays the terminal's.
package dev.supermux.net

import kotlinx.serialization.Serializable

/** One conversation the machine can import. [updatedAt] is ms since the epoch; [live] = a terminal has it open now. */
@Serializable
data class ImportableSessionDto(
    val agent: String = "claude",
    val id: String,
    val cwd: String,
    val title: String,
    val firstPrompt: String = "",
    val gitBranch: String? = null,
    val updatedAt: Long = 0,
    val bytes: Long = 0,
    val entrypoint: String? = null,
    val live: Boolean = false,
)

@Serializable
data class ImportableSessionsDto(val agent: String = "claude", val sessions: List<ImportableSessionDto> = emptyList())

/** One import's outcome: the new session, or why this one could not be brought in. */
@Serializable
data class ImportResultDto(val id: String, val ok: Boolean, val sessionId: String? = null, val name: String? = null, val error: String? = null)

@Serializable internal data class ImportSessionsBody(val agent: String, val ids: List<String>)
@Serializable internal data class ImportSessionsResponse(val results: List<ImportResultDto> = emptyList())
