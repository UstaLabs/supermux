package dev.supermux.desktop.update

import dev.supermux.desktop.platform.DesktopOs
import dev.supermux.desktop.platform.OsCommand
import dev.supermux.desktop.platform.openCommand
import dev.supermux.desktop.platform.windowsPowerShell
import dev.supermux.fs.hostParent
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.update.ClientPlatform
import dev.supermux.update.ClientUpdateChecker
import dev.supermux.update.ClientUpdateStatus
import io.ktor.client.HttpClient
import java.awt.Desktop
import java.io.File
import java.util.prefs.Preferences

/**
 * The OS-bound half of desktop's self-update: which platform this is, where the release feed lives,
 * and how to hand a downloaded installer (.deb / .msi / .dmg) or a URL to the desktop environment.
 *
 * Renamed from `AppUpdate` in cluster G5 — `update/AppUpdate.kt` is the SHARED screen + banner now,
 * and a basename may exist in only one app module.
 */
object DesktopUpdateSource {
    private val prefs: Preferences = Preferences.userRoot().node("dev/supermux/desktop/app_update")
    private const val KEY_DISMISSED = "dismissed_latest"
    private const val KEY_BACKGROUND = "background_updates"
    private const val KEY_INSTALLING = "installing_version"
    private const val KEY_RESULT = "install_result_file"

    internal fun platform(os: DesktopOs = DesktopOs.current): ClientPlatform = when (os) {
        DesktopOs.WINDOWS -> ClientPlatform.DESKTOP_WINDOWS
        DesktopOs.MACOS -> ClientPlatform.DESKTOP_MACOS
        DesktopOs.LINUX -> ClientPlatform.DESKTOP_LINUX
    }

    fun installerExtension(platform: ClientPlatform = platform()): String = when (platform) {
        ClientPlatform.DESKTOP_WINDOWS -> "msi"
        ClientPlatform.DESKTOP_MACOS -> "dmg"
        else -> "deb"
    }

    suspend fun check(http: HttpClient, currentVersion: String = DESKTOP_APP_VERSION): ClientUpdateStatus {
        return ClientUpdateChecker(http).check(
            platform = platform(),
            currentVersion = currentVersion,
        )
    }

    private const val UPDATE_ELEVATE_EXE = "SUPERMUX_UPDATE_ELEVATE_EXE"
    private const val UPDATE_ELEVATE_ARGS = "SUPERMUX_UPDATE_ELEVATE_ARGS"
    private const val UPDATE_LAUNCH_STATUS = "SUPERMUX_UPDATE_LAUNCH_STATUS"

    /** Where the macOS swap helper writes its outcome (#172); the Windows helper gets the path inside its script. */
    private const val UPDATE_RESULT = "SUPERMUX_UPDATE_RESULT"

    /**
     * What the launcher writes to its status file: the elevated helper [LAUNCH_STARTED], or the prompt [LAUNCH_DECLINED]
     * (cancelled, timed out, or an account that needs an administrator). A file, not an exit code: the headless conhost
     * that keeps the launcher windowless always exits 0, whatever PowerShell inside it answered (seen on the VM).
     */
    internal const val LAUNCH_STARTED = "started"
    internal const val LAUNCH_DECLINED = "declined"

    /** The launcher's status file for an install of [installer] (#172). */
    internal fun launchStatusFile(installer: File): File = File(installer.absoluteFile.parentFile, "launch-status.txt")

    /** The result file for an install of [installer]: next to it, in the update's own temp folder (#172). */
    internal fun resultFile(installer: File): File = File(installer.absoluteFile.parentFile, "install-result.txt")

    /**
     * #172 (Ahmet chose this): the Windows update asks for permission BEFORE the app quits. The MSI installs per machine
     * (Program Files), so msiexec needs UAC. #113's helper asked for it only after the app had gone: a prompt that came
     * late, could sit behind other windows or in the taskbar, and when it was declined or timed out (msiexec 1602) the
     * app reopened on the old version without a word, and the same update was offered again: the loop.
     *
     * Now the app, still in front right after the click, runs this launcher, which starts the elevated helper through
     * ShellExecute's `runas` (one UAC prompt, in front). Declined: Start-Process throws (or returns nothing) and the
     * launcher writes [LAUNCH_DECLINED]; the app stays open and says so. Accepted: it writes [LAUNCH_STARTED] and the
     * app quits; the helper ([windowsElevatedHelper]) does the rest. The launcher is a constant, its data rides in the
     * environment, never as code; `-ErrorAction Stop` because a declined prompt is a NON-terminating error otherwise.
     */
    internal const val WINDOWS_ELEVATE_SCRIPT =
        "\$env:PSModulePath = \$PSHOME + '\\Modules'; \$s = '$LAUNCH_DECLINED'; " +
            "try { \$p = Start-Process -FilePath \$env:$UPDATE_ELEVATE_EXE -ArgumentList \$env:$UPDATE_ELEVATE_ARGS " +
            "-Verb RunAs -WindowStyle Hidden -PassThru -ErrorAction Stop; if (\$p) { \$s = '$LAUNCH_STARTED' } } catch {}; " +
            "Set-Content -LiteralPath \$env:$UPDATE_LAUNCH_STATUS -Value \$s"

    /**
     * msiexec's own command line for [msi]: `/passive` (a progress bar, no wizard, no folder or files-in-use question),
     * no restart, into [installDir] (the folder the running app was installed in, so the upgrade stays there), with a
     * verbose log next to the MSI. msiexec parses this line itself; a Windows path can hold no double quote.
     */
    internal fun msiexecArguments(msi: File, installDir: String?, log: File): String = buildString {
        append("/i \"${msi.absolutePath}\" /passive /norestart")
        installDir?.trimEnd('\\', '/')?.takeIf { it.isNotEmpty() }?.let { append(" INSTALLDIR=\"$it\"") }
        append(" /l*v \"${log.absolutePath}\"")
    }

    private fun base64(text: String): String = java.util.Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    /**
     * The elevated helper (#172), run as `-EncodedCommand`: wait for the app to exit (Windows Installer replaces its
     * files only once they are free), check the MSI is the one the app handed over ([sha256], so nothing swapped it in
     * the user's temp folder meanwhile), run msiexec with a progress bar only (#113's `/passive INSTALLDIR`; already
     * elevated, so no second prompt), write its exit code to [result], then start the app again UNELEVATED through
     * explorer.exe (the user's own shell starts it; an app started from here would run as admin), whatever the install
     * answered. Every path rides as base64 decoded in the helper's memory: data never becomes code, and no file in
     * between that a user-level process could swap after the prompt was answered.
     */
    internal fun windowsElevatedHelper(
        msi: File, installDir: String?, app: String?, appPid: Long, sha256: String, result: File, root: String,
    ): String {
        require(sha256.matches(Regex("[0-9A-Fa-f]{64}"))) { "not a sha256: $sha256" }
        val log = File(msi.absoluteFile.parentFile, msi.nameWithoutExtension + ".log")
        fun d(value: String) = "(D '${base64(value)}')"
        return "\$ErrorActionPreference = 'Continue'; \$env:PSModulePath = \$PSHOME + '\\Modules'; " +
            "function D([string]\$s) { [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String(\$s)) }; " +
            "\$msi = ${d(msi.absolutePath)}; \$app = ${d(app ?: "")}; \$result = ${d(result.absolutePath)}; " +
            "try { Wait-Process -Id $appPid -Timeout 120 -ErrorAction SilentlyContinue } catch {}; " +
            "\$r = 'not-started'; " +
            "try { if ((Get-FileHash -LiteralPath \$msi -Algorithm SHA256).Hash -ne '${sha256.uppercase()}') { \$r = 'changed' } " +
            "else { \$p = Start-Process -FilePath ${d("$root\\System32\\msiexec.exe")} -ArgumentList ${d(msiexecArguments(msi, installDir, log))} -Wait -PassThru; " +
            "\$r = [string]\$p.ExitCode } } catch {}; " +
            "try { Set-Content -LiteralPath \$result -Value \$r } catch {}; " +
            "if (\$app -and (Test-Path -LiteralPath \$app)) { Start-Process -FilePath ${d("$root\\explorer.exe")} -ArgumentList ([string][char]34 + \$app + [char]34) }"
    }

    /** The name of our signed elevated updater (#172 B), in the app's resources and copied next to the MSI. */
    internal const val UPDATER_EXE = "supermux-update.exe"

    /**
     * `supermux-update.exe`'s command line (windows-update-helper/SupermuxUpdate.cs): msi, sha256, msiexec's arguments
     * (#113's `/passive INSTALLDIR`), app, the app's pid, the result file, each the base64 of its UTF-8 text (`-` for an
     * empty one), so the line holds no quote or space to get wrong on its way through ShellExecute.
     */
    internal fun updaterArguments(msi: File, installDir: String?, app: String?, appPid: Long, sha256: String, result: File): String {
        require(sha256.matches(Regex("[0-9A-Fa-f]{64}"))) { "not a sha256: $sha256" }
        val log = File(msi.absoluteFile.parentFile, msi.nameWithoutExtension + ".log")
        return listOf(msi.absolutePath, sha256.uppercase(), msiexecArguments(msi, installDir, log), app ?: "", appPid.toString(), result.absolutePath)
            // An empty argument vanishes on a Windows command line: "-" (not in base64's alphabet) stands for one.
            .joinToString(" ") { if (it.isEmpty()) "-" else base64(it) }
    }

    /**
     * Our updater, copied next to [msi] from the app's resources: it can't run from the install folder, whose files the
     * install replaces. Null when this app has none (a dev run) or the copy fails: the PowerShell helper then stands in.
     */
    private fun stageUpdater(msi: File): File? = runCatching {
        val dir = System.getProperty(dev.supermux.desktop.host.HostBinaries.RESOURCES_PROP)?.takeIf { it.isNotBlank() } ?: return null
        val source = File(dir, UPDATER_EXE).takeIf { it.isFile } ?: return null
        val target = File(msi.absoluteFile.parentFile, UPDATER_EXE)
        source.copyTo(target, overwrite = true)
    }.getOrNull()

    /** PowerShell's `-EncodedCommand`: the script as base64 of its UTF-16LE bytes. No quote of it reaches a command line. */
    internal fun encodedCommand(script: String): String = java.util.Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))

    /**
     * Windows MSI: the launcher ([WINDOWS_ELEVATE_SCRIPT] in Windows PowerShell under a headless conhost, so no window
     * opens) that asks for permission and starts the elevated helper. [app] is the running app's launcher (jpackage's
     * `jpackage.app-path`), [appPid] this process, [sha256] the MSI's. Tools are named by their System32 paths
     * ([systemRoot], `%SystemRoot%`): a bare name is looked up in the app's folder and the PATH first. Null elsewhere:
     * the OS opens the installer.
     *
     * [updater] is our signed `supermux-update.exe`, copied next to the MSI (#172 B): the prompt then names "supermux
     * updater" and our publisher. Its six arguments are base64 tokens ([updaterArguments]). Without it (a dev build),
     * the elevated helper is Windows PowerShell running [windowsElevatedHelper]: the same steps, a prompt that names
     * Windows PowerShell.
     */
    internal fun windowsUpdateCommand(
        os: DesktopOs,
        msi: File,
        app: String?,
        appPid: Long,
        sha256: String = "0".repeat(64),
        systemRoot: String? = System.getenv("SystemRoot"),
        updater: File? = null,
    ): OsCommand? {
        if (os != DesktopOs.WINDOWS || !msi.name.endsWith(".msi", ignoreCase = true)) return null
        val root = systemRoot?.takeIf { it.isNotBlank() }?.trimEnd('\\', '/') ?: "C:\\Windows"
        val installDir = app?.takeIf { it.isNotBlank() }?.let(::hostParent)
        val (exe, args) = if (updater != null) {
            updater.absolutePath to updaterArguments(msi, installDir, app?.takeIf { it.isNotBlank() }, appPid, sha256, resultFile(msi))
        } else {
            val helper = windowsElevatedHelper(msi, installDir, app?.takeIf { it.isNotBlank() }, appPid, sha256, resultFile(msi), root)
            windowsPowerShell(root) to "-NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden " +
                "-EncodedCommand ${encodedCommand(helper)}"
        }
        return OsCommand(
            listOf(
                "$root\\System32\\conhost.exe", "--headless", windowsPowerShell(root),
                "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", WINDOWS_ELEVATE_SCRIPT,
            ),
            mapOf(
                UPDATE_ELEVATE_EXE to exe,
                UPDATE_ELEVATE_ARGS to args,
                UPDATE_LAUNCH_STATUS to launchStatusFile(msi).absolutePath,
            ),
        )
    }

    /**
     * Run the launcher and wait for the prompt's answer: true (the helper runs, the app must quit) or a throw that
     * leaves the app open and says why. [run] runs it to the end and gives what it wrote to its status file (null when
     * nothing: then the app stays, since quitting with no helper would be the silent loop again).
     */
    internal fun askAndHandOff(cmd: OsCommand, run: (OsCommand) -> String?): Boolean =
        when (run(cmd)?.trim()?.removePrefix("\uFEFF")?.trim()) {
            LAUNCH_STARTED -> true
            LAUNCH_DECLINED -> throw IllegalStateException(localized(Str.update_permission_declined))
            // No answer at all: the launcher never ran (#172's dead conhost was one way). Not "declined": nobody was asked.
            else -> throw IllegalStateException(localized(Str.update_launch_failed))
        }

    /** Remember where this install's helper writes its answer (#172), with no stale answer left there. */
    private fun expectResult(installer: File) {
        val result = resultFile(installer)
        runCatching { result.delete() }
        prefs.put(KEY_RESULT, result.absolutePath)
    }

    /** What the last install's helper answered (#172), read once: the file and the pref are gone afterwards. */
    fun takeInstallResult(): String? {
        val path = prefs.get(KEY_RESULT, null) ?: return null
        prefs.remove(KEY_RESULT)
        val file = File(path)
        val text = runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()
        runCatching { file.delete() }
        return text?.trim()?.removePrefix("﻿")?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Hand a downloaded installer to the OS. True when the app must now quit: a Windows MSI, which the helper installs
     * once this process is gone (its broker was stopped before, see DesktopAppUpdater.install). Public since G1:
     * [DesktopAppUpdater] splits the old download-and-open into the two halves the shared `AppUpdater` seam exposes.
     */
    fun openInstaller(file: File): Boolean {
        if (DesktopOs.current == DesktopOs.WINDOWS && file.name.endsWith(".msi", ignoreCase = true)) {
            val cmd = windowsUpdateCommand(DesktopOs.current, file, System.getProperty("jpackage.app-path"), ProcessHandle.current().pid(), sha256(file), updater = stageUpdater(file))!!
            expectResult(file)
            val status = launchStatusFile(file)
            return askAndHandOff(cmd) { c ->
                runCatching { status.delete() }
                // Stdin stays open while the launcher runs: its headless conhost ends PowerShell at once on EOF (#172).
                val p = c.start(closeStdin = false)
                try {
                    if (!p.waitFor(PERMISSION_PROMPT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) p.destroy()
                } finally {
                    runCatching { p.outputStream.close() }
                }
                runCatching { status.takeIf { it.isFile }?.readText() }.getOrNull()
            }
        }
        val app = System.getProperty("jpackage.app-path")
        if (file.name.endsWith(".deb") && linuxRestarts(DesktopOs.current, app, File(PKEXEC).canExecute())) {
            return installLinuxDeb(file, app, ProcessHandle.current().pid(), run = { dev.supermux.desktop.host.SystemOsEnv.runResult(it, PASSWORD_PROMPT_MS).exit }, start = { it.start() })
        }
        val bundle = macBundle(app)
        if (file.name.endsWith(".dmg") && bundle != null && macRestarts(DesktopOs.current, app) { it.canWrite() }) {
            val mount = java.nio.file.Files.createTempDirectory("supermux-update-mount").toFile()
            expectResult(file)
            return installMacDmg(
                file, bundle, ProcessHandle.current().pid(), mount,
                run = { dev.supermux.desktop.host.SystemOsEnv.runResult(it, COPY_MS).exit },
                findApp = { m -> m.listFiles()?.firstOrNull { it.name.endsWith(".app") } },
                start = { it.start() },
            )
        }
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
            Desktop.getDesktop().open(file)
            return false
        }
        openCommand(file.absolutePath).start(ProcessBuilder.Redirect.INHERIT)
        return false
    }

    /** How long Windows' permission prompt may stay open before the update gives up (#172). */
    private const val PERMISSION_PROMPT_MS = 10 * 60_000L

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02X".format(it) }
    }

    // ── Linux (#113): "Restart to update" ──

    private const val UPDATE_RELAUNCH_APP = "SUPERMUX_UPDATE_APP"
    private const val UPDATE_RELAUNCH_PID = "SUPERMUX_UPDATE_APP_PID"
    private const val PKEXEC = "/usr/bin/pkexec"

    /** How long the password prompt may stay open before the update gives up. */
    private const val PASSWORD_PROMPT_MS = 10 * 60_000L

    /** The .deb installed with one password prompt: polkit's pkexec runs dpkg as root. Absolute paths, never the PATH. */
    internal fun linuxInstallArgv(deb: File): List<String> = listOf(PKEXEC, "/usr/bin/dpkg", "-i", deb.absolutePath)

    /** Linux restarts to update when the app is the packaged one ([app], jpackage's launcher) and pkexec is there. */
    internal fun linuxRestarts(os: DesktopOs, app: String?, pkexecPresent: Boolean): Boolean =
        os == DesktopOs.LINUX && !app.isNullOrBlank() && pkexecPresent

    /**
     * The relaunch helper: waits (up to ~2 min) for the app's process to end, then starts the app again, detached. Its
     * paths come in the environment, never as code.
     */
    internal const val LINUX_RELAUNCH_SCRIPT =
        "i=0; while kill -0 \"\$$UPDATE_RELAUNCH_PID\" 2>/dev/null && [ \$i -lt 600 ]; do sleep 0.2; i=\$((i+1)); done; " +
            "[ -x \"\$$UPDATE_RELAUNCH_APP\" ] && setsid \"\$$UPDATE_RELAUNCH_APP\" >/dev/null 2>&1 < /dev/null &"

    internal fun linuxRelaunchCommand(app: String, appPid: Long): OsCommand = OsCommand(
        listOf("/bin/sh", "-c", LINUX_RELAUNCH_SCRIPT),
        mapOf(UPDATE_RELAUNCH_APP to app, UPDATE_RELAUNCH_PID to appPid.toString()),
    )

    /**
     * Install [deb] while the app still runs (Linux replaces a running program's files), and only when that worked
     * start the relaunch helper: true, the app must now quit. A cancelled password prompt (pkexec's 126) or a failed
     * dpkg throws, with the app left running.
     */
    internal fun installLinuxDeb(deb: File, app: String, appPid: Long, run: (List<String>) -> Int, start: (OsCommand) -> Any): Boolean {
        when (val exit = run(linuxInstallArgv(deb))) {
            0 -> Unit
            126, 127 -> throw IllegalStateException("The update was cancelled, so supermux wasn't updated.")
            else -> throw IllegalStateException("The update couldn't be installed (dpkg exit $exit).")
        }
        start(linuxRelaunchCommand(app, appPid))
        return true
    }

    // ── macOS (#113): "Restart to update" ──

    private const val SWAP_BUNDLE = "SUPERMUX_UPDATE_BUNDLE"
    private const val SWAP_NEW = "SUPERMUX_UPDATE_NEW"
    private const val SWAP_OPEN = "SUPERMUX_UPDATE_OPEN"

    /** How long mounting and copying the new app may take. */
    private const val COPY_MS = 5 * 60_000L

    /** The installed bundle (`…/Supermux Desktop.app`) jpackage's launcher [app] runs from; null outside an .app (a dev run). */
    internal fun macBundle(app: String?): File? {
        var f = app?.takeIf { it.isNotBlank() }?.let(::File) ?: return null
        while (true) {
            if (f.name.endsWith(".app")) return f
            f = f.parentFile ?: return null
        }
    }

    /** macOS restarts to update when the installed bundle's folder is [writable] without a password. */
    internal fun macRestarts(os: DesktopOs, app: String?, writable: (File) -> Boolean): Boolean {
        if (os != DesktopOs.MACOS) return false
        val bundle = macBundle(app) ?: return false
        return bundle.parentFile?.let(writable) == true
    }

    /** Where the new bundle waits, next to the installed one (same volume, so the swap is a rename). */
    private fun macStaged(bundle: File) = File(bundle.parentFile, ".${bundle.name}.update")

    /**
     * The swap helper: waits (up to ~2 min) for the app to exit, moves the installed bundle aside, the new one into its
     * place, removes the old one and opens the new one. If the new one can't take its place the old one goes back, and
     * the result file (#172) says so: `0` swapped, `swap` not. Its paths come in the environment, never as code.
     */
    internal const val MAC_SWAP_SCRIPT =
        "i=0; while kill -0 \"\$$UPDATE_RELAUNCH_PID\" 2>/dev/null && [ \$i -lt 600 ]; do sleep 0.2; i=\$((i+1)); done; " +
            "old=\"\$$SWAP_BUNDLE.old\"; rm -rf \"\$old\"; r=swap; " +
            "if mv \"\$$SWAP_BUNDLE\" \"\$old\"; then " +
            "if mv \"\$$SWAP_NEW\" \"\$$SWAP_BUNDLE\"; then rm -rf \"\$old\"; r=0; else mv \"\$old\" \"\$$SWAP_BUNDLE\"; fi; fi; " +
            "[ -n \"\$$UPDATE_RESULT\" ] && echo \"\$r\" > \"\$$UPDATE_RESULT\"; " +
            "\"\$$SWAP_OPEN\" \"\$$SWAP_BUNDLE\" >/dev/null 2>&1 < /dev/null &"

    internal fun macSwapCommand(bundle: File, appPid: Long, opener: String = "/usr/bin/open", result: File? = null): OsCommand = OsCommand(
        listOf("/bin/sh", "-c", MAC_SWAP_SCRIPT),
        mapOf(
            SWAP_BUNDLE to bundle.absolutePath, SWAP_NEW to macStaged(bundle).absolutePath,
            SWAP_OPEN to opener, UPDATE_RELAUNCH_PID to appPid.toString(),
            UPDATE_RESULT to (result?.absolutePath ?: ""),
        ),
    )

    /**
     * While the app still runs: mount [dmg] at [mount], copy the app in it ([findApp]) next to [bundle], unmount, then
     * start the swap helper: true, the app must now quit. Anything that fails throws, with the app left running and
     * no copy left behind.
     */
    internal fun installMacDmg(
        dmg: File, bundle: File, appPid: Long, mount: File,
        run: (List<String>) -> Int, findApp: (File) -> File?, start: (OsCommand) -> Any,
    ): Boolean {
        val staged = macStaged(bundle)
        run(listOf("/usr/bin/hdiutil", "attach", "-nobrowse", "-readonly", "-noautoopen", "-mountpoint", mount.absolutePath, dmg.absolutePath))
            .takeIf { it != 0 }?.let { throw IllegalStateException("The update couldn't be opened (hdiutil exit $it).") }
        try {
            val newApp = findApp(mount) ?: throw IllegalStateException("The update has no app in it.")
            staged.deleteRecursively()
            run(listOf("/usr/bin/ditto", newApp.absolutePath, staged.absolutePath)).takeIf { it != 0 }?.let {
                staged.deleteRecursively()
                throw IllegalStateException("The update couldn't be copied (ditto exit $it).")
            }
        } finally {
            run(listOf("/usr/bin/hdiutil", "detach", mount.absolutePath, "-quiet"))
        }
        start(macSwapCommand(bundle, appPid, result = resultFile(dmg)))
        return true
    }

    /** Whether this app's installer restarts it by itself: the Windows MSI, or a packaged Linux app with pkexec. */
    fun restartsToUpdate(): Boolean = when (installerExtension()) {
        "msi" -> true
        "deb" -> linuxRestarts(DesktopOs.current, System.getProperty("jpackage.app-path"), File(PKEXEC).canExecute())
        "dmg" -> macRestarts(DesktopOs.current, System.getProperty("jpackage.app-path")) { it.canWrite() }
        else -> false
    }

    /** AWT's browser first; otherwise [openCommand], which never hands the URL to `cmd` (an `&` would split it). */
    fun openUrl(url: String) {
        runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(java.net.URI(url))
            } else {
                openCommand(url).start()
            }
        }
    }

    fun isDismissed(latestVersion: String): Boolean =
        prefs.get(KEY_DISMISSED, null) == latestVersion

    fun dismiss(latestVersion: String) {
        prefs.put(KEY_DISMISSED, latestVersion)
    }

    /** "Download updates in the background" (#113): on unless the user turned it off. */
    fun backgroundUpdates(): Boolean = prefs.getBoolean(KEY_BACKGROUND, true)

    fun setBackgroundUpdates(on: Boolean) {
        prefs.putBoolean(KEY_BACKGROUND, on)
    }

    /** The version the app's own install was started for (#113); null when none is pending. */
    fun installing(): String? = prefs.get(KEY_INSTALLING, null)

    fun setInstalling(version: String?) {
        if (version == null) prefs.remove(KEY_INSTALLING) else prefs.put(KEY_INSTALLING, version)
    }
}
