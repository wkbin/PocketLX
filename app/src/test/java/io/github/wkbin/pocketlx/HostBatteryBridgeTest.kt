package io.github.wkbin.pocketlx

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.telemetry.BatterySnapshot
import io.github.wkbin.pocketlx.telemetry.HostBatteryBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HostBatteryBridgeTest {

    @Test
    fun parseBatteryIntentMapsStatusAndUnitsCorrectly() {
        assertNull(HostBatteryBridge.parseBatteryIntent(null))

        val charging = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, 82)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC)
            putExtra(BatteryManager.EXTRA_PRESENT, true)
            putExtra(BatteryManager.EXTRA_VOLTAGE, 4120) // mV -> 4120000 uV
            putExtra(BatteryManager.EXTRA_TEMPERATURE, 315) // 31.5 C
        }
        val parsedCharging = HostBatteryBridge.parseBatteryIntent(charging)!!
        assertEquals(82, parsedCharging.capacityPercent)
        assertEquals("Charging", parsedCharging.status)
        assertTrue(parsedCharging.plugged)
        assertTrue(parsedCharging.present)
        assertEquals(4_120_000, parsedCharging.voltageMicroVolts)
        assertEquals(315, parsedCharging.tempDeciC)

        val discharging = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, 150)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, 0)
            putExtra(BatteryManager.EXTRA_VOLTAGE, 3_850_000) // already uV
        }
        val parsedDischarging = HostBatteryBridge.parseBatteryIntent(discharging)!!
        assertEquals(100, parsedDischarging.capacityPercent)
        assertEquals("Discharging", parsedDischarging.status)
        assertFalse(parsedDischarging.plugged)
        assertEquals(3_850_000, parsedDischarging.voltageMicroVolts)

        val full = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, 100)
            putExtra(BatteryManager.EXTRA_SCALE, 0)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_FULL)
        }
        assertEquals("Full", HostBatteryBridge.parseBatteryIntent(full)!!.status)
        assertEquals(100, HostBatteryBridge.parseBatteryIntent(full)!!.capacityPercent)

        val notCharging = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, 55)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_NOT_CHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB)
        }
        assertEquals("Not charging", HostBatteryBridge.parseBatteryIntent(notCharging)!!.status)
    }

    @Test
    fun writePowerSupplyTreeProducesValidLinuxSysfsLayout() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val root = File(context.cacheDir, "test_power_supply").apply { deleteRecursively() }
        val snap = BatterySnapshot(
            capacityPercent = 67,
            status = "Charging",
            plugged = true,
            present = true,
            voltageMicroVolts = 4_050_000,
            tempDeciC = 298
        )
        HostBatteryBridge.writePowerSupplyTree(root, snap)

        assertEquals("Battery\n", File(root, "BAT0/type").readText())
        assertEquals("1\n", File(root, "BAT0/present").readText())
        assertEquals("67\n", File(root, "BAT0/capacity").readText())
        assertEquals("Charging\n", File(root, "BAT0/status").readText())
        assertEquals("4050000\n", File(root, "BAT0/voltage_now").readText())
        assertEquals("298\n", File(root, "BAT0/temp").readText())
        val batUevent = File(root, "BAT0/uevent").readText()
        assertTrue(batUevent.contains("POWER_SUPPLY_NAME=BAT0"))
        assertTrue(batUevent.contains("POWER_SUPPLY_CAPACITY=67"))
        assertTrue(batUevent.contains("POWER_SUPPLY_STATUS=Charging"))

        assertEquals("Mains\n", File(root, "AC/type").readText())
        assertEquals("1\n", File(root, "AC/online").readText())
        assertTrue(File(root, "AC/uevent").readText().contains("POWER_SUPPLY_ONLINE=1"))

        root.deleteRecursively()
    }

    @Test
    fun lifecycleStartStopIsIdempotent() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val rootfs = File(context.cacheDir, "test_battery_rootfs").apply { mkdirs() }
        val bridge = HostBatteryBridge(context, rootfs)
        bridge.start()
        bridge.start()
        bridge.stop()
        bridge.stop()
        rootfs.deleteRecursively()
    }
}
