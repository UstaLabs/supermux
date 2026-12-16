// #117: applets as a device sees them (GET /applets). An applet is a personal web tool supermux runs on the host, at
// /a/<name>/; it is not a session and not a project. The broker owns the list; every device of a host shows the same
// one, and the same pins.
package dev.supermux.net

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class AppletDto(
    /** Stable; survives a rename. */
    val id: String,
    /** The folder and the route segment. */
    val name: String,
    val title: String = "",
    /** The applet's page, relative to the host ("/a/<name>/"). */
    val url: String = "",
    /** Its icon, relative to the host, or null: the app draws a lettered tile. */
    val iconUrl: String? = null,
    /** ok · invalid (its applet.json can't be used) · missing (its folder is gone). */
    val status: String = "ok",
    /** static · server */
    val kind: String = "static",
    val error: String? = null,
    /** Secrets it asks for that have no value or have expired: the "Needs you" of its menu and page. */
    val needsYou: List<AppletNeedDto> = emptyList(),
    /** Its place in the sidebar grid, or null when it isn't pinned. */
    val pin: Int? = null,
    val process: AppletProcessDto? = null,
    /** What its phone widget shows (its applet.json "widget" path), or null: the widget shows just its icon and name. */
    val summary: AppletSummaryDto? = null,
    /** #165: its whole widget, every size laid out ([WidgetDoc.parse]); null on an older broker or with no widget. */
    val widgetDoc: JsonObject? = null,
    /** Widgets v3: the same widget as a layout tree (docs/applets/widgets-v3.md); null on an older broker. Preferred over [widgetDoc]. */
    val widgetDoc3: JsonObject? = null,
    /** Its picture page, relative to the host ("/a/<name>/widget.html"), or null. */
    val widgetHtml: String? = null,
    val widgetAccent: String? = null,
    /** The actions its buttons run, by name. */
    val widgetActions: Map<String, AppletWidgetActionDto> = emptyMap(),
    val updatedBy: String? = null,
    val updatedAt: String = "",
    val createdAt: String = "",
)

/** A widget action: a tap on a [confirm] one opens the applet to confirm instead of running it. */
@Serializable
data class AppletWidgetActionDto(val title: String = "", val confirm: Boolean = false)

/** A widget's glance: "31" · "open" · up to three short lines. */
@Serializable
data class AppletSummaryDto(val value: String? = null, val label: String? = null, val lines: List<String> = emptyList())

@Serializable
data class AppletNeedDto(val secret: String, val state: String, val label: String? = null)

@Serializable
data class AppletProcessDto(
    /** starting · running · crashed · stopped */
    val state: String = "stopped",
    val restarts: Int = 0,
    val startedAt: String? = null,
    val error: String? = null,
)

/** The applets the sidebar grid shows, in order: the pinned ones by their place. */
fun List<AppletDto>.pinned(): List<AppletDto> = filter { it.pin != null }.sortedBy { it.pin }

/** How many applets the sidebar grid holds (desktop 3×3); a phone shows the first [PHONE_PINS]. */
const val MAX_APPLET_PINS = 9
const val PHONE_PINS = 8

/** GET /applets/<name>: everything Applet info shows. */
@Serializable
data class AppletDetailDto(
    val id: String,
    val name: String,
    val title: String = "",
    val url: String = "",
    val iconUrl: String? = null,
    val status: String = "ok",
    val kind: String = "static",
    val stopped: Boolean = false,
    val error: String? = null,
    val needsYou: List<AppletNeedDto> = emptyList(),
    val pin: Int? = null,
    val process: AppletProcessDto? = null,
    val secrets: List<AppletSecretDto> = emptyList(),
    val jobs: List<AppletJobDto> = emptyList(),
    val settings: List<AppletSettingDto> = emptyList(),
    val backups: List<AppletBackupDto> = emptyList(),
    val data: AppletDataDto? = null,
    /** Its start command, from applet.json; null for a static applet. */
    val run: String? = null,
    /** Its folder on the host. */
    val folder: String = "",
    /** Where it is on devices' launchers (On your devices). */
    val installs: List<AppletInstallDto> = emptyList(),
    /** Who last changed it, readable: the chat's name for an agent; null for a device or the machine. */
    val updatedByName: String? = null,
    val updatedBy: String? = null,
    val updatedAt: String = "",
    val createdAt: String = "",
)

@Serializable
data class AppletSecretDto(
    val name: String,
    /** set · missing · expired */
    val state: String,
    val expiresAt: String? = null,
    val updatedAt: String? = null,
    val updatedBy: String? = null,
    /** applet.json asks for it (false: a value kept for a name it no longer asks for). */
    val wanted: Boolean = true,
    /** Words for it from applet.json ("Gmail read-only sign-in"), when it gives them. */
    val label: String? = null,
)

@Serializable
data class AppletJobDto(val name: String, val label: String? = null, val every: String = "", val running: Boolean = false, val lastRun: AppletJobRunSummaryDto? = null)

@Serializable
data class AppletJobRunSummaryDto(val startedAt: String = "", val finishedAt: String? = null, val exitCode: Int? = null, val trigger: String = "")

/** One run of a job, with the tail of what it printed. */
@Serializable
data class AppletJobRunDto(
    val id: Long = 0,
    val job: String = "",
    val trigger: String = "",
    val startedAt: String = "",
    val finishedAt: String? = null,
    val exitCode: Int? = null,
    val output: String = "",
)

@Serializable
data class AppletSettingDto(
    val key: String,
    val label: String = "",
    val type: String = "text",
    val options: List<String>? = null,
    val value: String? = null,
)

@Serializable
data class AppletBackupDto(val id: String, val kind: String = "nightly", val createdAt: String = "", val why: String? = null, val bytes: Long = 0)

@Serializable
data class AppletDataDto(
    val dir: String = "",
    val tables: List<AppletTableDto> = emptyList(),
    val files: Int = 0,
    val bytes: Long = 0,
    val databaseBytes: Long = 0,
)

@Serializable
data class AppletTableDto(val name: String, val rows: Long = 0, val file: String = "")

@Serializable
internal data class AppletValueBody(val value: String, val expiresAt: String? = null)

@Serializable
internal data class AppletTitleBody(val title: String)

/** POST /applets/<name>/ask's answer: the chat that took the message. */
@Serializable
data class AppletAskResponse(val ok: Boolean = true, val sessionId: String = "", val session: String = "")

@Serializable
internal data class AppletAskBody(val text: String, val agent: String? = null)

@Serializable
data class AppletInstallDto(val device: String = "", val where: String = "", val at: String = "")

@Serializable
internal data class AppletWhereBody(val where: String)
