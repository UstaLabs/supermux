package dev.supermux.desktop.platform

import com.sun.jna.Memory
import com.sun.jna.Structure
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Card #86 part 2: a focused window on a locked screen, or behind sleeping displays, counted as
 * someone reading the chat open there, and muted that chat's push on the phone in his pocket.
 */
class ScreenWatchTest {
    private class FakeProbe(var state: ScreenState? = ScreenState()) : ScreenProbe {
        var fails = false
        override fun read(): ScreenState? = if (fails) error("probe broke") else state
    }

    private fun seenAfterPoll(probe: ScreenProbe): Boolean = ScreenWatch(probe).also { it.pollOnce() }.seen.value

    @Test fun anAwakeUnlockedScreenIsSeen() {
        assertTrue(seenAfterPoll(FakeProbe(ScreenState(locked = false, displaysAsleep = false))))
    }

    @Test fun aLockedScreenIsNotSeen() {
        assertFalse(seenAfterPoll(FakeProbe(ScreenState(locked = true))))
    }

    @Test fun sleepingDisplaysAreNotSeen() {
        assertFalse(seenAfterPoll(FakeProbe(ScreenState(displaysAsleep = true))))
    }

    @Test fun unlockingMakesTheScreenSeenAgain() {
        val probe = FakeProbe(ScreenState(locked = true))
        val watch = ScreenWatch(probe)
        watch.pollOnce()
        assertFalse(watch.seen.value)
        probe.state = ScreenState()
        watch.pollOnce()
        assertTrue(watch.seen.value)
    }

    // Detection must never hide the desktop for good: an OS that cannot tell, or a probe that
    // breaks, leaves the screen counted as seen, which is how it behaved before this existed.
    @Test fun aProbeThatCannotTellLeavesTheScreenSeen() {
        assertTrue(seenAfterPoll(FakeProbe(state = null)))
    }

    @Test fun aProbeThatFailsLeavesTheScreenSeen() {
        assertTrue(seenAfterPoll(FakeProbe().apply { fails = true }))
    }

    // WTSSessionInfoEx's SessionFlags: WTS_SESSIONSTATE_LOCK is 0, _UNLOCK is 1, _UNKNOWN is -1.
    @Test fun windowsSessionFlagsSayWhetherTheSessionIsLocked() {
        assertEquals(true, windowsSessionLocked(0))
        assertEquals(false, windowsSessionLocked(1))
        assertNull(windowsSessionLocked(-1))
    }

    /** WTSINFOEX_LEVEL1_W up to its first LARGE_INTEGER, which is what sets the struct's 8-byte alignment. */
    @Structure.FieldOrder("SessionId", "SessionState", "SessionFlags", "WinStationName", "UserName", "DomainName", "LogonTime")
    class WtsInfoExLevel1 : Structure() {
        @JvmField var SessionId = 0
        @JvmField var SessionState = 0
        @JvmField var SessionFlags = 0
        @JvmField var WinStationName = ShortArray(33) // WCHAR[WINSTATIONNAME_LENGTH + 1]
        @JvmField var UserName = ShortArray(21) // WCHAR[USERNAME_LENGTH + 1]
        @JvmField var DomainName = ShortArray(18) // WCHAR[DOMAIN_LENGTH + 1]
        @JvmField var LogonTime = 0L // LARGE_INTEGER
    }

    @Structure.FieldOrder("Level", "Data")
    class WtsInfoExW : Structure() {
        @JvmField var Level = 0
        @JvmField var Data = WtsInfoExLevel1()
        fun offsetOf(field: String) = fieldOffset(field).toLong()
    }

    // #170 (GitHub #85): the probe read SessionFlags at 12, which is SessionState. WTSActive (0) there
    // read as "locked", so an unlocked, focused Windows window counted as nobody looking and every
    // reply raised a toast. The level-1 struct's LARGE_INTEGERs make it start at 8, not 4.
    @Test fun windowsSessionFlagsAreReadWhereWtsInfoExKeepsThem() {
        val data = WtsInfoExW().offsetOf("Data")
        assertEquals(8L, data)
        assertEquals(data + 8, WTSINFOEX_SESSION_FLAGS_OFFSET)
    }

    @Test fun anActiveUnlockedWindowsSessionIsNotLocked() {
        val info = Memory(WtsInfoExW().size().toLong()).apply {
            clear()
            setInt(0, 1) // Level 1
            setInt(8, 1) // SessionId
            setInt(12, 0) // SessionState = WTSActive
            setInt(16, 1) // SessionFlags = WTS_SESSIONSTATE_UNLOCK
        }
        assertEquals(false, windowsSessionLockedIn(info))
        info.setInt(16, 0) // WTS_SESSIONSTATE_LOCK
        assertEquals(true, windowsSessionLockedIn(info))
    }

    // GUID_CONSOLE_DISPLAY_STATE's data byte: 0 off, 1 on, 2 dimmed. A dimmed display still shows.
    @Test fun windowsDisplayStateSaysWhetherTheDisplaysSleep() {
        assertTrue(windowsDisplayAsleep(0))
        assertFalse(windowsDisplayAsleep(1))
        assertFalse(windowsDisplayAsleep(2))
    }

    @Test fun linuxCannotTell() {
        assertNull(screenProbe(DesktopOs.LINUX).read())
    }

    // The real probes on the OS they are for: a missing or misnamed export would throw here, and
    // the watch would silently count the screen as seen forever. CI's windows-desktop lane runs the
    // first; the second needs a Mac. A CI session may not be able to say, so only the call is checked.
    @Test fun theWindowsProbeCallsWindowsWithoutFailing() {
        assumeTrue("Windows only", DesktopOs.current == DesktopOs.WINDOWS)
        WindowsScreenProbe.readOrThrow()
    }

    @Test fun theMacProbeCallsMacOsWithoutFailing() {
        assumeTrue("macOS only", DesktopOs.current == DesktopOs.MACOS)
        MacScreenProbe.readOrThrow()
    }
}
