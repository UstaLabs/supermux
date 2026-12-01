package dev.supermux.net

// Client-side helpers for the New Session launcher's thinking-level picker. The
// available levels come from the broker (GET /reasoning-levels?agent=&model=,
// BrokerApi.getReasoningLevels) so there's one source of truth across agents
// (Claude static, Codex per-model, Cursor/OpenCode none). These only decide what
// to show and which level a new session defaults to. Mirrors the reasoning-level
// helpers of the retired Vue PWA (retired Vue PWA; see git history before 2026-09-12)
// so all clients behave identically.

/** Show the control only when there's a real choice to make (>1 level). */
fun showReasoningPicker(levels: List<ReasoningLevel>): Boolean = levels.size > 1

/**
 * Canonical low → high rank for effort/reasoning ids (matches
 * `src/core/models/reasoning-levels.ts` CLAUDE_EFFORT_ORDER + GENERIC_ORDER).
 * Broker lists *should* already be low→high, but some agents / models reverse or
 * scramble them — clients must re-sort before display and speedometer mapping.
 */
private val EFFORT_RANK_LOW_TO_HIGH: List<String> = listOf(
    "minimal",
    "low",
    "medium",
    "high",
    "xhigh",
    "max",
    "extra_high",
)

/** Rank for sort: known ids get 0..n; unknown ids sort after known ones, by id. */
fun effortRank(id: String): Int {
    val idx = EFFORT_RANK_LOW_TO_HIGH.indexOf(id)
    return if (idx >= 0) idx else 1_000
}

/**
 * Sort levels **low → high** using [effortRank], independent of broker array order.
 * Stable for unknown ids (secondary sort by id).
 */
fun sortEffortLevelsLowToHigh(levels: List<ReasoningLevel>): List<ReasoningLevel> =
    levels.sortedWith(compareBy({ effortRank(it.id) }, { it.id }))

/**
 * Map a session's effort catalog + current id into Speedometer inputs.
 *
 * @return [Pair] of `(levels, value)` where `levels` is the step count and
 *   `value` is **1-based** (1 = lowest effort, `levels` = highest). Unknown /
 *   missing current → middle step. Empty catalog → `(1, 1)`.
 */
fun effortSpeedometerParams(current: String?, levels: List<ReasoningLevel>): Pair<Int, Int> {
    val ordered = sortEffortLevelsLowToHigh(levels)
    val n = ordered.size
    if (n == 0) return 1 to 1
    val idx = current?.takeIf { it.isNotBlank() }?.let { id ->
        ordered.indexOfFirst { it.id == id }
    }?.takeIf { it >= 0 }
    val value1Based = if (idx != null) idx + 1 else (n + 1) / 2
    return n to value1Based
}

/**
 * The level a new session starts with: the user's last pick ([stored]) when this agent/model offers it, else the
 * nearest offered level BELOW it (never above), else the lowest offered. null when nothing was ever picked, or there
 * are no levels: the session then names no effort and the agent runs at its own default. Never a hidden "high" or
 * "max" default (#161: an unset Claude session ran at max, 2.24x the usage). Mirrors the broker's fitReasoningLevel.
 */
fun resolveReasoningLevel(levels: List<ReasoningLevel>, stored: String?): String? {
    if (levels.isEmpty() || stored.isNullOrBlank()) return null
    val ordered = sortEffortLevelsLowToHigh(levels)
    if (ordered.any { it.id == stored }) return stored
    if (stored !in EFFORT_RANK_LOW_TO_HIGH) return ordered.first().id // can't place it: the lightest, never the heaviest
    val want = effortRank(stored)
    return (ordered.lastOrNull { effortRank(it.id) <= want } ?: ordered.first()).id
}
