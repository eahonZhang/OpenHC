package io.github.gcbond.openhc.startup

import io.github.gcbond.openhc.wireless.AutoHold
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 开机静默连接：开机分流、后台等待建立没有、什么时候把界面带到前台。 */
class SilentConnectPolicyTest {

    private val booleans = listOf(false, true)

    @Test
    fun silentOffKeepsTheOldBootPathForEveryInput() {
        for (identity in booleans) for (permissions in booleans) for (hotspot in booleans) {
            assertEquals(
                BootRoute.OPEN_UI,
                SilentConnectPolicy.route(
                    silent = false, identityLoaded = identity,
                    wirelessPermissionsGranted = permissions, hotspotSupported = hotspot,
                ),
                "身份参数=$identity 权限=$permissions 本地热点=$hotspot",
            )
        }
    }

    @Test
    fun missingUiOnlyPrerequisitesOpenTheUi() {
        assertEquals(BootRoute.UI_FOR_IDENTITY, route(identityLoaded = false))
        assertEquals(BootRoute.UI_FOR_IDENTITY, route(identityLoaded = false, hotspotSupported = false), "身份参数优先说明")
        assertEquals(BootRoute.OPEN_UI, route(hotspotSupported = false), "系统没有本地热点：用不了无线，打开界面说明原因")
        assertEquals(BootRoute.UI_FOR_PERMISSIONS, route(wirelessPermissionsGranted = false))
        assertEquals(BootRoute.SILENT_WIRELESS, route())
        assertFalse(BootRoute.SILENT_WIRELESS.opensUi)
        for (r in listOf(BootRoute.OPEN_UI, BootRoute.UI_FOR_IDENTITY, BootRoute.UI_FOR_PERMISSIONS)) {
            assertTrue(r.opensUi, "$r")
        }
    }

    @Test
    fun silentWaitsInTheBackgroundWhenAllPrerequisitesAreMet() {
        val route = BootRoute.SILENT_WIRELESS
        assertEquals(SilentCheck.PENDING, SilentConnectPolicy.check(route, snapshot(), deadlineReached = false), "还没判断过")
        assertEquals(SilentCheck.OPEN_UI, SilentConnectPolicy.check(route, snapshot(), deadlineReached = true), "到点还没判断出来")
        assertEquals(SilentCheck.WAITING, SilentConnectPolicy.check(route, snapshot(wirelessWaiting = true), deadlineReached = false))
        assertEquals(SilentCheck.WAITING, SilentConnectPolicy.check(route, snapshot(wirelessWaiting = true), deadlineReached = true))
    }

    @Test
    fun wirelessStandsByWhenAutoConnectIsReady() {
        val route = BootRoute.SILENT_WIRELESS
        // 都准备好了：待命，等手机蓝牙连上时系统把本应用叫起来。
        assertEquals(SilentCheck.STANDBY, SilentConnectPolicy.check(route, snapshot(hold = AutoHold.READY), deadlineReached = false))
        // 车机开机时蓝牙常比应用晚：先接着看，到点就待命。
        assertEquals(SilentCheck.PENDING, SilentConnectPolicy.check(route, snapshot(hold = AutoHold.BLUETOOTH_OFF), deadlineReached = false))
        assertEquals(SilentCheck.STANDBY, SilentConnectPolicy.check(route, snapshot(hold = AutoHold.BLUETOOTH_OFF), deadlineReached = true))
        // 只有界面能补上的：打开界面，由首页说明。
        for (hold in listOf(
            AutoHold.NO_KNOWN_PHONE, AutoHold.OVERLAY_MISSING, AutoHold.DISABLED,
            AutoHold.BLUETOOTH_ADDRESS_MISSING, AutoHold.PERMISSIONS_MISSING, AutoHold.IDENTITY_MISSING,
            AutoHold.HOTSPOT_UNSUPPORTED, AutoHold.START_FAILED,
        )) {
            assertEquals(SilentCheck.OPEN_UI, SilentConnectPolicy.check(route, snapshot(hold = hold), deadlineReached = false), "$hold")
        }
    }

    @Test
    fun uiRoutesNeverWaitInTheBackground() {
        for (r in listOf(BootRoute.OPEN_UI, BootRoute.UI_FOR_IDENTITY, BootRoute.UI_FOR_PERMISSIONS)) {
            assertEquals(SilentCheck.OPEN_UI, SilentConnectPolicy.check(r, snapshot(wirelessWaiting = true), false), "$r")
        }
    }

    @Test
    fun outcomeNamesWhatIsWaiting() {
        assertEquals(BootOutcome.SILENT_WIRELESS, SilentConnectPolicy.outcome(BootRoute.SILENT_WIRELESS, SilentCheck.WAITING))
        assertEquals(BootOutcome.SILENT_STANDBY, SilentConnectPolicy.outcome(BootRoute.SILENT_WIRELESS, SilentCheck.STANDBY))
        assertNull(SilentConnectPolicy.outcome(BootRoute.SILENT_WIRELESS, SilentCheck.PENDING))
        assertNull(SilentConnectPolicy.outcome(BootRoute.SILENT_WIRELESS, SilentCheck.OPEN_UI), "打开界面那条路自己记结果")
    }

    // ---------------------------------------------------------------- 带到前台

    @Test
    fun surfacesWhenProjectionStartsInTheBackground() {
        val tracker = SilentSurfaceTracker()
        assertNull(tracker.observe(false, WirelessPhase.CONNECTING, null, 1) { true })
        assertEquals(
            SilentSurfaceTracker.Surface(1, SilentSurfaceTracker.What.PROJECTION),
            tracker.observe(false, WirelessPhase.PROJECTING, null, 1) { true },
        )
        assertNull(tracker.observe(false, WirelessPhase.PROJECTING, null, 1) { true }, "同一次连接只带一次")
    }

    @Test
    fun nextConnectionSurfacesAgain() {
        val tracker = SilentSurfaceTracker()
        assertTrue(tracker.observe(false, WirelessPhase.PROJECTING, null, 1) { true } != null)
        assertNull(tracker.observe(false, WirelessPhase.IDLE, null, 1) { true })
        assertEquals(
            SilentSurfaceTracker.Surface(2, SilentSurfaceTracker.What.PROJECTION),
            tracker.observe(false, WirelessPhase.PROJECTING, null, 2) { true },
            "手机断开后回连上来是新的一次",
        )
    }

    @Test
    fun aVisibleUiIsLeftAloneEvenAfterTheDriverLeaves() {
        val tracker = SilentSurfaceTracker()
        assertNull(tracker.observe(true, WirelessPhase.PROJECTING, null, 1) { true }, "界面在前台时自己切到投屏页")
        assertNull(tracker.observe(false, WirelessPhase.PROJECTING, null, 1) { true }, "车主按了主页键离开：同一次连接不再拉回来")
    }

    @Test
    fun silentOffNeverSurfacesAndIsAskedOnlyWhenNeeded() {
        val tracker = SilentSurfaceTracker()
        var asked = 0
        val off = { asked++; false }
        assertNull(tracker.observe(false, WirelessPhase.CONNECTING, null, 1, off))
        assertEquals(0, asked, "没有要带的事，不读设置")
        assertNull(tracker.observe(true, WirelessPhase.PROJECTING, null, 1, off))
        assertEquals(0, asked, "界面在前台，不读设置")
        assertNull(tracker.observe(false, WirelessPhase.PROJECTING, null, 2, off))
        assertEquals(1, asked)
        assertNull(tracker.observe(false, WirelessPhase.PROJECTING, null, 2) { true }, "静默关着时看过的也算看过")
    }

    @Test
    fun screensTheDriverMustSeeAlsoSurface() {
        val tracker = SilentSurfaceTracker()
        assertEquals(
            SilentSurfaceTracker.What.PIN,
            tracker.observe(false, WirelessPhase.CONNECTING, WirelessStep.AUTH_PAIRING, 1) { true }?.what,
            "没配对过的手机靠广播找到车机，要输车机上的连接码",
        )
        assertNull(tracker.observe(false, WirelessPhase.CONNECTING, WirelessStep.AUTH_TRUSTED, 2) { true })
        assertNull(tracker.observe(false, WirelessPhase.WAITING_FOR_SCAN, null, 3) { true }, "等扫码不用看车机")
        assertEquals(
            SilentSurfaceTracker.What.PROJECTION,
            tracker.observe(false, WirelessPhase.PROJECTING, null, 4) { true }?.what,
        )
    }

    private fun route(
        identityLoaded: Boolean = true,
        wirelessPermissionsGranted: Boolean = true,
        hotspotSupported: Boolean = true,
    ) = SilentConnectPolicy.route(
        silent = true,
        identityLoaded = identityLoaded,
        wirelessPermissionsGranted = wirelessPermissionsGranted,
        hotspotSupported = hotspotSupported,
    )

    private fun snapshot(
        wirelessWaiting: Boolean = false,
        hold: AutoHold? = null,
    ) = SilentSnapshot(wirelessWaiting, hold)
}
