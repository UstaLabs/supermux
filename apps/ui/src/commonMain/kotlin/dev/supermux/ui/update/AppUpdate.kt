// The app updating itself (cluster G5): the sidebar's update card, the labels it and General's App version row
// (`ui/settings/pages/AppUpdateRows.kt`, #97) share, the shell's check, and the download on the fleet's downloads
// (#95). The full-pane update page is gone since #97: the card's "open the page" and File ▸ "Check for Updates…"
// land on General's App version row, which runs the same flow inline over the same [AppUpdater] seam.
package dev.supermux.ui.update

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.supermux.update.ClientUpdateStatus
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import androidx.compose.foundation.BorderStroke
import androidx.compose.material.icons.outlined.Redeem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.ui.platform.AppUpdater
import dev.supermux.ui.platform.DownloadedInstaller
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.whatsnew.highlightsFor
import dev.supermux.ui.platform.UpdateStatus
import dev.supermux.ui.theme.Radii
import dev.supermux.ui.theme.Space
import dev.supermux.ui.theme.Stroke
import dev.supermux.ui.work.rememberDownloads
import dev.supermux.work.DownloadCenter
import dev.supermux.work.DownloadPurpose
import dev.supermux.work.DownloadSource
import dev.supermux.work.DownloadState
import dev.supermux.work.DownloadedFile
import kotlin.math.roundToLong
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.delay
import dev.supermux.ui.platform.NoticeChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import dev.supermux.ui.platform.InFlightWork

// ── Pure labels ───────────────────────────────────────────────────────────────

/** `512 B` / `1.5 KB` / `2.0 MB`. Android's `AppUpdateNotifier.formatBytes`, without `java.util`. */
fun formatUpdateBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "${oneDecimal(kb)} KB"
    return "${oneDecimal(kb / 1024.0)} MB"
}

private fun oneDecimal(value: Double): String {
    val tenths = (value * 10).roundToLong()
    return "${tenths / 10}.${tenths % 10}"
}

/**
 * The download CTA's label while bytes are moving: a percentage when the length is known, a byte
 * count when it is not, and the bare verb before the first tick. Android showed this in the button
 * AND in its status-bar notification; the notifier now delegates here so both stay one wording.
 */
fun formatUpdateProgress(bytesReceived: Long, contentLength: Long?): String {
    val pct = if (contentLength != null && contentLength > 0) {
        ((bytesReceived * 100) / contentLength).toInt().coerceIn(0, 100)
    } else {
        null
    }
    return when {
        pct != null -> localized(Str.update_downloading_percent, pct)
        bytesReceived > 0 -> localized(Str.update_downloading_bytes, formatUpdateBytes(bytesReceived))
        else -> localized(Str.update_downloading)
    }
}

/**
 * The installer's file kind (`deb`/`msi`/`dmg`/`apk`) read off the release's download URL.
 *
 * Desktop's caption names the file it is about to open, and the seam only reports the kind AFTER a
 * download (`DownloadedInstaller.kind`) — the caption has to say it before. The URL is the same
 * fact, already on the status, so no new seam member is needed. Null when the URL is missing or
 * carries no recognisable extension.
 */
fun installerKindFrom(downloadUrl: String?): String? {
    // platform-ok: a download URL
    val path = downloadUrl?.substringBefore('?')?.substringBefore('#')?.substringAfterLast('/')
        ?: return null
    val ext = path.substringAfterLast('.', "").lowercase()
    return ext.takeIf { it in INSTALLER_EXTENSIONS }
}

/** Hoisted so the set is built once, not on every recomposition that renders the caption. */
private val INSTALLER_EXTENSIONS = setOf("deb", "msi", "dmg", "apk", "exe", "pkg", "appimage")

/**
 * The shell's update check: once per launch, then, where the host downloads updates in the background (desktop,
 * #113), a quiet prepare now and every [every] while the app runs, so a long-open app still finds a new release.
 */
suspend fun AppUpdater.keepUpdated(every: Duration = 6.hours) {
    check()
    if (!offersBackgroundUpdates) return
    while (true) {
        prepareInBackground()
        delay(every)
    }
}

/**
 * The updated app's one-time message (#113): "Updated to vX · all sessions reconnected" once [reconnected] says the
 * sessions are back, or plain "Updated to vX" if they aren't within [waitMs]. Nothing on a launch that wasn't an update.
 */
suspend fun AppUpdater.announceUpdate(notices: NoticeChannel, reconnected: Flow<Boolean>, waitMs: Long = 60_000) {
    // #172: an install that did not take is said at once, never a silent reopen on the old version.
    status.value.installFailure?.let { notices.show(it) }
    val version = justUpdatedTo ?: return
    val back = withTimeoutOrNull(waitMs) { reconnected.first { it } } == true
    notices.show(localized(if (back) Str.update_updated_reconnected else Str.update_updated, version))
    acknowledgeUpdated()
}

/** The caption under a Download: what it will open on this host. */
fun installCaption(kind: String?): String = when (kind) {
    // Android's wording — the notifier that posts this progress lives behind the seam.
    "apk" -> localized(Str.update_install_caption_apk)
    null -> localized(Str.update_install_caption)
    else -> localized(Str.update_install_caption_kind, kind.orEmpty())
}

// ── The download (#95) ────────────────────────────────────────────────────────

/**
 * [updater]'s download of [version] as one of the fleet's downloads (#95): the installer's file,
 * carrying the [DownloadedInstaller] itself as its handle — the activity bar's Install hands that
 * back to the updater. The updater keeps publishing its own status meanwhile, so the page still
 * shows its percentage. The transfer runs inside `fetch`, so cancelling the job (the bar's Cancel,
 * the app closing) stops it and the updater's own `finally` settles its phase: no `cancel` here.
 */
internal fun updaterSource(updater: AppUpdater, version: String): DownloadSource = object : DownloadSource {
    override suspend fun fetch(progress: (received: Long, total: Long?) -> Unit): DownloadedFile? {
        var size = 0L
        val installer = updater.download { received, total ->
            size = received
            progress(received, total)
        } ?: return null
        return DownloadedFile(updateName(version), INSTALLER_MIME, size, installer.location, handle = installer)
    }
}

/**
 * Download [release]'s installer as one of the fleet's [downloads] — or join the one already
 * running or done, so a finished download is never fetched twice — and, while the caller is still
 * here when it finishes, hand it to the OS at once, as before (R1). Leaving releases the claim:
 * the download carries on and waits in the activity bar. [onFailed] hears a download that failed
 * while the caller waited (the updater's status says why); the bar's Cancel is no failure.
 */
internal suspend fun downloadUpdate(
    downloads: DownloadCenter,
    updater: AppUpdater,
    release: ClientUpdateStatus,
    onFailed: () -> Unit,
) {
    // A newer release names its version; the fallback only keeps the key well formed.
    val version = release.latestVersion ?: "update"
    val key = "app-update:$version"
    val source = updaterSource(updater, version)
    val claim = downloads.start(key, updateName(version), INSTALLER_MIME, DownloadPurpose.Installer, source)
    try {
        val installer = claim.await()?.handle as? DownloadedInstaller
        when {
            installer != null -> updater.install(installer)
            downloads.items.value.firstOrNull { it.key == key }?.state is DownloadState.Failed -> onFailed()
        }
    } finally {
        claim.release()
    }
}

/** What the activity bar calls an update: "Supermux 1.1.0 is ready to install". */
private fun updateName(version: String) = "Supermux $version"

private const val INSTALLER_MIME = "application/octet-stream"

// ── Sidebar card ──────────────────────────────────────────────────────────────

/**
 * Whether [AppUpdateCard] draws for this status: a check found a newer, undismissed release. With background updates
 * on (#113) it waits, quietly, until that release is downloaded and [UpdateStatus.ready].
 */
val UpdateStatus.showsUpdateCard: Boolean
    get() = release?.updateAvailable == true && !dismissed && (!background || ready != null)

/** What a waiting "Restart to update" says (#113): an upload first, as the likelier and the longer. */
fun finishingLabel(work: List<InFlightWork.Kind>): String =
    localized(if (InFlightWork.Kind.Upload in work || work.isEmpty()) Str.update_finishing_upload else Str.update_finishing_recording)

/** The ready card's line where the installer reopens the app (#113): the agents carry on through the restart. */
val RESTART_CAPTION: String get() = localized(Str.update_restart_caption)

/**
 * The card's one muted line: what pressing Install will actually do on this host. Not a warning —
 * the agents live in the broker, a separate background service, so updating the app stops nothing.
 */
fun updateCardCaption(kind: String?): String = when (kind) {
    "apk" -> localized(Str.update_card_caption_apk)
    null -> localized(Str.update_card_caption)
    else -> localized(Str.update_card_caption_kind, kind.orEmpty())
}

/**
 * "Update available": a small card at the foot of the sidebar, just above its footer rail. A title
 * row with a dismiss, "vX is ready to install.", one muted line on what Install does, and two equal
 * buttons — **What's new** (a popover with the release's highlights and a link to the full notes)
 * and **Install** (download, then hand the installer to the OS). It replaced the strip that used
 * to run across the top of the whole app.
 *
 * The seam is the one General's App version row reads, so dismissing here settles there. The card never
 * checks on its own — the shell does, once per launch — because on a phone the sidebar is
 * recomposed every time the list comes back, and each of those would be another poll (and another
 * GitHub API read for the notes).
 *
 * Install's download is one of the fleet's (#95): it goes on when the card goes away (a phone opens
 * a chat over the sidebar) and then waits in the activity bar, whose Install finishes the job.
 *
 * @param onOpenPage where a failed download goes: the card has no room for the error text.
 */
@Composable
fun AppUpdateCard(
    onOpenPage: () -> Unit = {},
    modifier: Modifier = Modifier,
    updater: AppUpdater = LocalPlatform.current.updates,
) {
    val update by updater.status.collectAsState()
    AnimatedVisibility(
        visible = update.showsUpdateCard,
        modifier = modifier,
        enter = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
        exit = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
    ) {
        // A dismissal keeps the release, so the exit animation still has a card to draw.
        val release = update.release ?: return@AnimatedVisibility
        UpdateCardBody(update, release, onOpenPage, updater)
    }
}

@Composable
private fun UpdateCardBody(
    update: UpdateStatus,
    release: ClientUpdateStatus,
    onOpenPage: () -> Unit,
    updater: AppUpdater,
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val downloads = rememberDownloads()
    val installing = update.busy
    // #113: downloaded in the background; Windows' installer then closes, updates and reopens the app by itself.
    val ready = update.ready
    val restarts = ready != null && updater.restartsToUpdate
    // "Restart to update" pressed while the app's own work runs: it waits, saying what for.
    var waiting by remember { mutableStateOf(false) }
    val work by InFlightWork.active.collectAsState()
    val canInstall = ready != null || (release.canInstall && release.downloadUrl != null)
    val shape = RoundedCornerShape(Radii.md)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(Space.sm)
            .clip(shape)
            .background(cs.surfaceContainer)
            .border(Stroke.hairline, cs.onSurface.copy(alpha = 0.08f), shape)
            .padding(start = Space.lg, end = Space.sm, top = Space.md, bottom = Space.lg)
            .testTag("app_update_card"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Outlined.Redeem,
                contentDescription = null,
                tint = cs.onSurface,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                localized(if (ready != null) Str.update_ready else Str.update_available),
                color = cs.onSurface,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = { updater.dismiss() },
                modifier = Modifier.size(32.dp).testTag("app_update_card_dismiss"),
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = localized(Str.update_dismiss),
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.height(Space.sm))
        Column(Modifier.padding(end = Space.sm)) {
            Text(
                localized(if (ready != null) Str.update_card_downloaded else Str.update_card_ready, release.latestVersion.orEmpty()),
                color = cs.onSurface,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                modifier = Modifier.testTag("app_update_card_version"),
            )
            if (canInstall) {
                Spacer(Modifier.height(Space.sm))
                Text(
                    update.installFailure
                        ?: if (restarts) updater.restartCaption ?: RESTART_CAPTION else updateCardCaption(installerKindFrom(release.downloadUrl)),
                    color = if (update.installFailure != null) cs.error else cs.onSurfaceVariant,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
            Spacer(Modifier.height(Space.lg))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                val buttonHeight = Modifier.height(36.dp)
                // While bytes are moving the progress label needs the whole row.
                if (!installing) {
                    WhatsNewButton(release, updater, buttonHeight.weight(1f))
                }
                if (canInstall) {
                    Button(
                        onClick = {
                            scope.launch {
                                if (ready != null) {
                                    // The app's own work first (#113): an upload or a recording finishes, then the
                                    // restart goes ahead by itself. No dialog.
                                    waiting = true
                                    try {
                                        InFlightWork.active.first { it.isEmpty() }
                                    } finally {
                                        waiting = false
                                    }
                                    // Downloaded in the background: no second download. The card has no room for an
                                    // error: a failed hand-off opens the page.
                                    if (updater.install(ready) != null) onOpenPage()
                                    return@launch
                                }
                                downloadUpdate(downloads, updater, release) {
                                    val after = updater.status.value
                                    when {
                                        after.needsInstallPermission -> updater.openInstallPermissionSettings()
                                        // The failure text is on the status (and in the status bar on
                                        // Android); the card has no room for it, so open the page.
                                        else -> onOpenPage()
                                    }
                                }
                            }
                        },
                        enabled = !installing && !waiting,
                        shape = RoundedCornerShape(Radii.sm),
                        // Inverse ink: the one solid thing on the card, without a brand colour.
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.onSurface,
                            contentColor = cs.surface,
                            disabledContainerColor = cs.onSurface.copy(alpha = 0.08f),
                            disabledContentColor = cs.onSurfaceVariant,
                        ),
                        elevation = null,
                        contentPadding = PaddingValues(horizontal = Space.sm),
                        modifier = buttonHeight.weight(1f).testTag("app_update_card_update"),
                    ) {
                        Text(
                            when {
                                installing -> formatUpdateProgress(update.bytesReceived, update.contentLength)
                                waiting -> finishingLabel(work)
                                restarts -> localized(Str.update_restart)
                                else -> localized(Str.settings_update_install)
                            },
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/**
 * The card's secondary action. With highlights it opens a popover listing them (plus the full
 * notes link); with none it goes straight to the release notes, so the button never opens nothing.
 */
@Composable
private fun WhatsNewButton(release: ClientUpdateStatus, updater: AppUpdater, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    val highlights = highlightsFor(release.highlights, LocalPlatform.current.releasePlatform)
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(
            onClick = {
                if (highlights.isNotEmpty()) open = true else updater.openReleaseNotes()
            },
            shape = RoundedCornerShape(Radii.sm),
            border = BorderStroke(Stroke.hairline, cs.onSurface.copy(alpha = 0.16f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
            // Tight: at a 240dp sidebar the half-width button has ~76dp for its label.
            contentPadding = PaddingValues(horizontal = Space.sm),
            modifier = Modifier.fillMaxSize().testTag("app_update_card_whats_new"),
        ) {
            Text(localized(Str.update_whats_new), fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            shape = RoundedCornerShape(Radii.md),
            containerColor = cs.surfaceContainerHigh,
        ) {
            Column(
                Modifier
                    .widthIn(max = 320.dp)
                    .padding(horizontal = Space.lg, vertical = Space.sm)
                    .testTag("app_update_card_notes"),
                verticalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                Text(
                    localized(Str.update_whats_new_in, release.latestVersion.orEmpty()),
                    color = cs.onSurface,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                highlights.forEach { HighlightLine(it) }
                if (release.notesUrl != null) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(Radii.sm))
                            .clickable {
                                open = false
                                updater.openReleaseNotes()
                            }
                            .padding(vertical = Space.xs)
                            .testTag("app_update_card_full_notes"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        Text(localized(Str.update_full_notes), color
 = cs.onSurfaceVariant, fontSize = 12.sp)
                        Icon(
                            Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = null,
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HighlightLine(text: String) {
    val cs = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Top) {
        Box(
            Modifier
                .padding(top = 7.dp)
                .size(4.dp)
                .clip(CircleShape)
                .background(cs.onSurfaceVariant),
        )
        Spacer(Modifier.width(Space.sm))
        Text(text, color = cs.onSurface, fontSize = 13.sp, lineHeight = 18.sp)
    }
}
