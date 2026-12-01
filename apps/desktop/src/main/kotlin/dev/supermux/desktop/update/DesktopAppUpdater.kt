// Cluster G1: desktop's actual behind `Platform.updates`. The release-feed poll, the installer
// download and the "hand it to the OS" call all still live in [DesktopUpdateSource] (java.awt.Desktop,
// java.nio, java.util.prefs); this is the state machine over them that a SHARED update screen
// (cluster G5) drives.
package dev.supermux.desktop.update

import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.platform.AppUpdater
import dev.supermux.ui.platform.DownloadedInstaller
import dev.supermux.ui.platform.UpdatePhase
import dev.supermux.ui.platform.UpdateStatus
import dev.supermux.ui.platform.settled
import dev.supermux.update.ClientUpdateChecker
import dev.supermux.update.installerDownloadTimeouts
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

/**
 * The desktop client updating itself against supermux.dev/versions.json (GitHub fallback):
 * downloads the platform installer (.deb / .msi / .dmg) and opens it with the OS.
 *
 * The phases map 1:1 onto what the old shared update page kept in local `remember`s before the seam existed —
 * `loading` is [UpdatePhase.Checking], `installing` covers Downloading+Installing, `actionError` is
 * [UpdateStatus.error], and a check that could not produce a status at all leaves
 * [UpdateStatus.release] null, which is desktop's "Couldn't check for updates." case.
 */
class DesktopAppUpdater(
    private val http: HttpClient = HttpClient(CIO) { installerDownloadTimeouts() },
    override val currentVersion: String = DESKTOP_APP_VERSION,
    /** The remembered "download updates in the background" choice (#113); on until turned off. */
    private val loadBackground: () -> Boolean = { DesktopUpdateSource.backgroundUpdates() },
    private val saveBackground: (Boolean) -> Unit = { DesktopUpdateSource.setBackgroundUpdates(it) },
    /** Whether the installer closes, updates and reopens the app by itself: the Windows MSI's helper. */
    override val restartsToUpdate: Boolean = DesktopUpdateSource.restartsToUpdate(),
    /** The version an install was handed off for, kept across the restart so the updated app can say so (#113). */
    private val loadInstalling: () -> String? = { DesktopUpdateSource.installing() },
    private val saveInstalling: (String?) -> Unit = { DesktopUpdateSource.setInstalling(it) },
    /** Hands the installer to the OS; true when the app must quit for it (Windows). */
    private val openInstaller: (File) -> Boolean = { DesktopUpdateSource.openInstaller(it) },
    /** What the last install's helper answered (#172): msiexec's exit code, or the macOS swap's outcome; read once. */
    private val loadInstallResult: () -> String? = { DesktopUpdateSource.takeInstallResult() },
    /** Windows asks permission (UAC) for the update (#172): the restart caption says so. */
    private val windows: Boolean = DesktopUpdateSource.installerExtension() == "msi",
    private val openUrl: (String) -> Unit = { DesktopUpdateSource.openUrl(it) },
) : AppUpdater {
    /**
     * #172: an install was handed off for a version this launch isn't: it did not take. Said once (the page, the card
     * and a notice), never a silent reopen on the old version that offers the same update again.
     */
    private val installFailure: String? = run {
        val result = loadInstallResult()
        val pending = loadInstalling()
        failedInstallMessage(pending, currentVersion, result)?.also { saveInstalling(null) }
    }

    private val state = MutableStateFlow(UpdateStatus(background = loadBackground(), installFailure = installFailure))

    /** The release [UpdateStatus.ready] was downloaded for: a newer one makes it stale. */
    private var readyVersion: String? = null

    /** Quits the app (set by Main.kt): the Windows MSI upgrade needs our files released. */
    @Volatile var onQuitForInstaller: (() -> Unit)? = null

    override val status: StateFlow<UpdateStatus> = state.asStateFlow()

    /** Desktop packages carry no version CODE (that is Android's monotonic build counter). */
    override val currentVersionCode: Int? = null

    override suspend fun check(): UpdateStatus {
        // A live download/install owns the phase: the page and the banner BOTH check on open, and
        // opening one mid-download must not flip Downloading → Checking (losing the progress and
        // re-enabling the CTA). Poll again when it settles.
        if (state.value.busy) return state.value
        state.value = state.value.copy(phase = UpdatePhase.Checking, error = null)
        val result = runCatching { DesktopUpdateSource.check(http, currentVersion) }
        val background = state.value.background
        val next = result.fold(
            onSuccess = { s ->
                UpdateStatus(
                    phase = if (s.updateAvailable) UpdatePhase.Available else UpdatePhase.UpToDate,
                    release = s,
                    dismissed = s.latestVersion?.let { DesktopUpdateSource.isDismissed(it) } == true,
                    background = background,
                    // A download waits only for the release it was made for.
                    ready = state.value.ready?.takeIf { s.updateAvailable && readyVersion == s.latestVersion },
                    // Said until the next install is started, or until the feed says there is nothing newer to install.
                    installFailure = state.value.installFailure?.takeIf { s.updateAvailable || s.latestVersion == null },
                )
            },
            onFailure = { e ->
                UpdateStatus(
                    phase = UpdatePhase.Failed, error = e.message, background = background, ready = state.value.ready,
                    installFailure = state.value.installFailure,
                )
            },
        )
        state.value = next
        return next
    }

    override suspend fun download(
        onProgress: (received: Long, total: Long?) -> Unit,
    ): DownloadedInstaller? = withContext(Dispatchers.IO) {
        val url = state.value.release?.downloadUrl ?: return@withContext null
        state.value = state.value.copy(
            phase = UpdatePhase.Downloading,
            error = null,
            bytesReceived = 0L,
            contentLength = null,
        )
        // A caller that navigates away cancels this coroutine mid-transfer; without the `finally`
        // the phase would stay Downloading forever and every CTA stays disabled.
        try {
            val bytes = try {
                ClientUpdateChecker(http).download(url) { received, total ->
                    state.value = state.value.copy(bytesReceived = received, contentLength = total)
                    onProgress(received, total)
                }
            } catch (e: CancellationException) {
                // Not a failure: the CALLER went away (navigating off the page). Let it propagate
                // so the `finally` settles the phase instead of showing a spurious "Download
                // failed" under a disabled CTA.
                throw e
            } catch (e: Throwable) {
                state.value = state.value.copy(phase = UpdatePhase.Failed, error = e.message ?: "Download failed")
                return@withContext null
            }
            val ext = DesktopUpdateSource.installerExtension()
            val file = try {
                val dir = Files.createTempDirectory("supermux-update").toFile()
                File(dir, "supermux-update.$ext").also { it.writeBytes(bytes) }
            } catch (e: Throwable) {
                state.value = state.value.copy(
                    phase = UpdatePhase.Failed,
                    error = e.message ?: "Could not write installer",
                )
                return@withContext null
            }
            state.value = state.value.copy(
                bytesReceived = bytes.size.toLong(),
                contentLength = bytes.size.toLong(),
            )
            DownloadedInstaller(location = file.absolutePath, kind = ext)
        } finally {
            if (state.value.phase == UpdatePhase.Downloading) state.value = state.value.settled()
        }
    }

    override suspend fun install(installer: DownloadedInstaller): String? = withContext(Dispatchers.IO) {
        state.value = state.value.copy(phase = UpdatePhase.Installing, error = null, installFailure = null)
        // Remembered across the restart, so the updated app can say it was updated (#113).
        val version = state.value.release?.latestVersion
        try {
            saveInstalling(version)
            val mustQuit = openInstaller(File(installer.location))
            // Windows: msiexec replaces the app's files only after this process is gone.
            if (mustQuit) onQuitForInstaller?.invoke()
            // The OS installer is up; this process keeps running until it is replaced, so the page
            // must settle back to a usable state (the old `installing = false`) rather than stay
            // Installing with every CTA disabled.
            state.value = state.value.settled()
            null
        } catch (e: Throwable) {
            saveInstalling(null)
            val msg = e.message ?: "Could not open installer"
            // #172: said with the way out (the installer from the browser), the app still open.
            state.value = state.value.copy(phase = UpdatePhase.Failed, error = null, installFailure = msg)
            msg
        }
    }

    override val offersBackgroundUpdates: Boolean = true

    override val restartCaption: String?
        get() = if (windows) localized(Str.update_restart_caption_windows) else null

    override fun openInstallerDownload() {
        openUrl(state.value.release?.downloadUrl ?: LATEST_RELEASE_URL)
    }

    override val justUpdatedTo: String?
        get() = loadInstalling()?.takeIf { it == currentVersion }

    override fun acknowledgeUpdated() = saveInstalling(null)

    override fun setBackgroundUpdates(on: Boolean) {
        saveBackground(on)
        state.value = state.value.copy(background = on)
    }

    override suspend fun prepareInBackground() {
        if (!state.value.background || state.value.busy) return
        val found = check()
        val release = found.release ?: return
        if (found.phase != UpdatePhase.Available || !release.canInstall || found.ready != null) return
        // Quiet: no card while it downloads (the card shows a background update only once it is ready); a failed
        // download leaves nothing ready, and the next launch's check tries again.
        val installer = download { _, _ -> } ?: return
        readyVersion = release.latestVersion
        state.value = state.value.copy(ready = installer)
    }

    override fun openReleaseNotes() {
        state.value.release?.notesUrl?.let { DesktopUpdateSource.openUrl(it) }
    }

    /** Desktop installs a `.deb`/`.msi`/`.dmg` through the OS; there is no permission to grant. */
    override fun openInstallPermissionSettings() {}

    override fun dismiss() {
        state.value.release?.latestVersion?.let { DesktopUpdateSource.dismiss(it) }
        state.value = state.value.copy(dismissed = true)
    }

    companion object {
        /** Where every installer is, when the feed hasn't answered this launch. */
        const val LATEST_RELEASE_URL = "https://github.com/UstaLabs/supermux/releases/latest"

        /**
         * #172: why this launch is still [current] after an install was handed off for [pending]; null when it wasn't,
         * or it took. [result] is what the helper wrote: msiexec's exit code on Windows (1602 and 1223: the permission
         * prompt was cancelled or timed out, from an older helper; 1625: policy forbids it; 3010/1641: done, Windows must
         * restart; `changed`: the MSI was swapped before the elevated helper ran), `swap` when
         * macOS couldn't put the new app in place, null when nothing was written (an older helper, or none ran).
         */
        internal fun failedInstallMessage(pending: String?, current: String, result: String?): String? {
            if (pending == null || pending == current || current == "dev") return null
            return when (result) {
                "1602", "1223" -> localized(Str.update_failed_declined, pending)
                "1625" -> localized(Str.update_failed_policy, pending)
                "3010", "1641" -> localized(Str.update_failed_reboot, pending)
                "swap" -> localized(Str.update_failed_swap, pending)
                // `changed`: the MSI was not the one handed over, so nothing was installed.
                null, "0", "not-started", "changed" -> localized(Str.update_failed, pending)
                else -> localized(Str.update_failed_code, pending, result)
            }
        }

        /**
         * The one updater for the process. `DesktopPlatform` is built per theme mount, and a new
         * updater per mount would drop an in-flight download's progress (and leak an `HttpClient`).
         */
        val shared: DesktopAppUpdater by lazy { DesktopAppUpdater() }
    }

}
