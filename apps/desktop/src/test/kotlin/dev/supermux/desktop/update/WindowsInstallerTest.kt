package dev.supermux.desktop.update

import dev.supermux.desktop.platform.DesktopOs
import dev.supermux.desktop.platform.OsCommand
import java.io.File
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #113: the in-app update ran `msiexec /i <msi>` with its full UI, so Windows showed the setup wizard (where to install,
 * then a files-in-use question) over an upgrade that needs none of it. It runs msiexec with a progress bar only into the
 * folder the app runs from, then starts the app again.
 *
 * #172: the MSI installs per machine, so msiexec needs UAC, and #113 asked for it only after the app had quit: declined
 * or timed out (1602), the app reopened on the old version without a word, and the same update was offered again. The
 * app now asks BEFORE it quits (a launcher that starts the helper elevated); declined, the app stays open and says so.
 */
class WindowsInstallerTest {
    // A real folder on the host: a `C:\\…` path has no parent on the Linux lane, and the log goes next to the MSI.
    private val msi = File(createTempDirectory().toFile(), "supermux-windows.msi")
    private val app = "C:\\Program Files\\supermux\\supermux.exe"
    private val hash = "AB".repeat(32)

    private fun update(app: String? = this.app, systemRoot: String? = "C:\\Windows") =
        DesktopUpdateSource.windowsUpdateCommand(DesktopOs.of("Windows 11"), msi, app, appPid = 4242, sha256 = hash, systemRoot = systemRoot)!!

    /** The elevated helper's script, decoded from the launcher's `-EncodedCommand`. */
    private fun helper(cmd: OsCommand = update()): String {
        val b64 = cmd.env.getValue("SUPERMUX_UPDATE_ELEVATE_ARGS").substringAfter("-EncodedCommand ").trim()
        return String(Base64.getDecoder().decode(b64), Charsets.UTF_16LE)
    }

    /** Every base64 literal the helper decodes with `D '…'`, decoded. */
    private fun data(script: String): List<String> =
        Regex("D '([A-Za-z0-9+/=]+)'").findAll(script).map { String(Base64.getDecoder().decode(it.groupValues[1]), Charsets.UTF_8) }.toList()

    @Test fun theLauncherAsksForPermissionAndOnlyTheHelperRunsElevated() {
        val cmd = update()
        assertEquals(
            listOf("C:\\Windows\\System32\\conhost.exe", "--headless", "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"),
            cmd.argv.take(3),
        )
        assertEquals(DesktopUpdateSource.WINDOWS_ELEVATE_SCRIPT, cmd.argv.last())
        assertTrue("-Verb RunAs" in DesktopUpdateSource.WINDOWS_ELEVATE_SCRIPT)
        // A declined prompt is a non-terminating error unless stopped on: it would read as "started".
        assertTrue("-ErrorAction Stop" in DesktopUpdateSource.WINDOWS_ELEVATE_SCRIPT)
        // The headless conhost always exits 0: the answer goes to a status file next to the MSI.
        assertTrue("Set-Content -LiteralPath \$env:SUPERMUX_UPDATE_LAUNCH_STATUS" in DesktopUpdateSource.WINDOWS_ELEVATE_SCRIPT)
        assertEquals(File(msi.parentFile, "launch-status.txt").absolutePath, cmd.env["SUPERMUX_UPDATE_LAUNCH_STATUS"])
        assertEquals("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", cmd.env["SUPERMUX_UPDATE_ELEVATE_EXE"])
        // Java can't escape a double quote inside a Windows argument; the launcher and its data need none.
        assertFalse(DesktopUpdateSource.WINDOWS_ELEVATE_SCRIPT.contains('"'))
        assertFalse(cmd.env.getValue("SUPERMUX_UPDATE_ELEVATE_ARGS").contains('"'))
        assertFalse(cmd.argv.any { it.contains("supermux-windows.msi") || it.contains("Program Files") })
    }

    @Test fun theHelperRunsMsiexecQuietlyIntoTheFolderTheAppRunsFrom() {
        val values = data(helper())
        assertTrue("C:\\Windows\\System32\\msiexec.exe" in values, values.toString())
        assertTrue(
            "/i \"${msi.absolutePath}\" /passive /norestart INSTALLDIR=\"C:\\Program Files\\supermux\" " +
                "/l*v \"${File(msi.parentFile, "supermux-windows.log").absolutePath}\"" in values,
            values.toString(),
        )
        assertTrue(app in values)
        assertTrue(File(msi.parentFile, "install-result.txt").absolutePath in values)
    }

    @Test fun dataNeverBecomesCodeInTheElevatedHelper() {
        val script = helper()
        assertFalse(script.contains("Program Files") || script.contains(msi.absolutePath) || script.contains("msiexec.exe"), script)
        assertFalse(script.contains('"'), script)
        assertFailsWith<IllegalArgumentException> {
            DesktopUpdateSource.windowsUpdateCommand(DesktopOs.of("Windows 11"), msi, app, 1, sha256 = "x'; calc; '", systemRoot = "C:\\Windows")
        }
    }

    @Test fun theHelperWaitsChecksTheMsiInstallsSaysWhatItAnsweredThenStartsTheAppUnelevated() {
        val script = helper()
        val wait = script.indexOf("Wait-Process -Id 4242")
        val check = script.indexOf("Get-FileHash")
        val install = script.indexOf("-Wait -PassThru")
        val write = script.indexOf("Set-Content -LiteralPath \$result")
        val relaunch = script.indexOf("Test-Path -LiteralPath \$app")
        assertTrue(wait in 0 until check && check < install && install < write && write < relaunch, script)
        assertTrue("-ne '$hash'" in script, "the MSI the app handed over, not one swapped in later")
        assertTrue("\$r = [string]\$p.ExitCode" in script)
        // Never as admin: the user's own shell starts the app.
        assertTrue("C:\\Windows\\explorer.exe" in data(script))
        assertFalse(script.substring(relaunch).contains("-Verb"))
    }

    // #172 B: with our signed updater the prompt names "supermux updater" and our publisher; same steps, same data.
    @Test fun withOurUpdaterThePromptIsOursAndItsArgumentsAreBase64Tokens() {
        val updater = File(msi.parentFile, "supermux-update.exe")
        val cmd = DesktopUpdateSource.windowsUpdateCommand(
            DesktopOs.of("Windows 11"), msi, app, appPid = 4242, sha256 = hash, systemRoot = "C:\\Windows", updater = updater,
        )!!
        assertEquals(DesktopUpdateSource.WINDOWS_ELEVATE_SCRIPT, cmd.argv.last(), "the same launcher asks")
        assertEquals(updater.absolutePath, cmd.env["SUPERMUX_UPDATE_ELEVATE_EXE"])
        val tokens = cmd.env.getValue("SUPERMUX_UPDATE_ELEVATE_ARGS").split(" ")
        assertEquals(6, tokens.size)
        assertTrue(tokens.all { it.matches(Regex("[A-Za-z0-9+/=]+")) }, "no quote or space to escape: $tokens")
        val values = tokens.map { String(Base64.getDecoder().decode(it), Charsets.UTF_8) }
        assertEquals(
            listOf(
                msi.absolutePath, hash,
                "/i \"${msi.absolutePath}\" /passive /norestart INSTALLDIR=\"C:\\Program Files\\supermux\" " +
                    "/l*v \"${File(msi.parentFile, "supermux-windows.log").absolutePath}\"",
                app, "4242", File(msi.parentFile, "install-result.txt").absolutePath,
            ),
            values,
        )
        // An empty argument would vanish on a Windows command line: "-" stands for it, six tokens stay six.
        val noApp = DesktopUpdateSource.updaterArguments(msi, null, null, 1, hash, File("r")).split(" ")
        assertEquals(6, noApp.size)
        assertEquals("-", noApp[3])
    }

    @Test fun aDeclinedPromptLeavesTheAppOpenAndSaysWhy() {
        val e = assertFailsWith<IllegalStateException> { DesktopUpdateSource.askAndHandOff(update()) { DesktopUpdateSource.LAUNCH_DECLINED } }
        assertTrue(!e.message.isNullOrBlank())
        val silent = assertFailsWith<IllegalStateException>("no word from the launcher: stay open") { DesktopUpdateSource.askAndHandOff(update()) { null } }
        assertTrue(silent.message != e.message, "a launcher that never ran is not a declined prompt")
        assertTrue(DesktopUpdateSource.askAndHandOff(update()) { "\uFEFFstarted\r\n" }, "accepted: the app quits for the helper")
    }

    @Test fun withoutAKnownAppFolderTheInstallKeepsItsOwnFolderAndNothingIsRelaunched() {
        val script = helper(update(app = null))
        assertFalse(data(script).any { it.contains("INSTALLDIR") })
        assertTrue("\$app = (D '')" in script, script)
    }

    @Test fun windowsToolsAreNamedByTheirSystem32Paths() {
        val cmd = update(systemRoot = "D:\\WIN\\")
        assertEquals("D:\\WIN\\System32\\conhost.exe", cmd.argv.first())
        assertTrue("D:\\WIN\\System32\\msiexec.exe" in data(helper(cmd)))
        assertEquals("C:\\Windows\\System32\\conhost.exe", update(systemRoot = null).argv.first())
    }

    @Test fun elsewhereTheOsOpensTheInstaller() {
        assertNull(DesktopUpdateSource.windowsUpdateCommand(DesktopOs.of("Linux"), File("/tmp/supermux.deb"), null, 1))
        assertNull(DesktopUpdateSource.windowsUpdateCommand(DesktopOs.of("Mac OS X"), File("/tmp/supermux.dmg"), null, 1))
        assertNull(DesktopUpdateSource.windowsUpdateCommand(DesktopOs.of("Windows 11"), File("C:\\x\\notes.txt"), app, 1))
    }
}
