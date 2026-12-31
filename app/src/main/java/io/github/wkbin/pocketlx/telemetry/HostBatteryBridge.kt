package io.github.wkbin.pocketlx.telemetry

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File

data class BatterySnapshot(
    val capacityPercent: Int,
    val status: String,
    val plugged: Boolean,
    val present: Boolean,
    val voltageMicroVolts: Int,
    val tempDeciC: Int
)

/**
 * Mirrors live Android BatteryManager telemetry into
 * `<rootfs>/run/pocketlx/power_supply/{BAT0,AC}` so PocketLX's VFS redirect
 * for `/sys/class/power_supply` exposes real phone battery and charging state
 * to Linux desktop widgets and CLI tools (upower, acpi, fastfetch, KDE/XFCE).
 */
class HostBatteryBridge(
    private val context: Context,
    private val rootfsDir: File
) {
    companion object {
        private const val TAG = "PocketLX_Battery"
        const val POWER_SUPPLY_REL_DIR = "run/pocketlx/power_supply"

        fun parseBatteryIntent(intent: Intent?): BatterySnapshot? {
            if (intent == null) return null
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val capacity = if (level >= 0 && scale > 0) {
                ((level * 100L) / scale).toInt().coerceIn(0, 100)
            } else {
                100
            }
            val statusCode = intent.getIntExtra(
                BatteryManager.EXTRA_STATUS,
                BatteryManager.BATTERY_STATUS_UNKNOWN
            )
            val statusStr = when (statusCode) {
                BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
                BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
                BatteryManager.BATTERY_STATUS_FULL -> "Full"
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
                else -> "Unknown"
            }
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            val present = intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)
            val rawVoltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0).coerceAtLeast(0)
            // Android EXTRA_VOLTAGE is in millivolts; Linux sysfs voltage_now is microvolts.
            val voltageUv = if (rawVoltage in 1..100_000) rawVoltage * 1000 else rawVoltage
            val tempDeciC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
            return BatterySnapshot(
                capacityPercent = capacity,
                status = statusStr,
                plugged = plugged,
                present = present,
                voltageMicroVolts = voltageUv,
                tempDeciC = tempDeciC
            )
        }

        fun writePowerSupplyTree(powerSupplyRoot: File, snapshot: BatterySnapshot) {
            val batDir = File(powerSupplyRoot, "BAT0")
            val acDir = File(powerSupplyRoot, "AC")
            if (!batDir.exists()) batDir.mkdirs()
            if (!acDir.exists()) acDir.mkdirs()
            powerSupplyRoot.setReadable(true, false)
            powerSupplyRoot.setExecutable(true, false)
            batDir.setReadable(true, false)
            batDir.setExecutable(true, false)
            acDir.setReadable(true, false)
            acDir.setExecutable(true, false)

            val presentVal = if (snapshot.present) "1" else "0"
            val onlineVal = if (snapshot.plugged) "1" else "0"

            writeSysfsFile(File(batDir, "type"), "Battery\n")
            writeSysfsFile(File(batDir, "present"), "$presentVal\n")
            writeSysfsFile(File(batDir, "capacity"), "${snapshot.capacityPercent}\n")
            writeSysfsFile(File(batDir, "status"), "${snapshot.status}\n")
            writeSysfsFile(File(batDir, "voltage_now"), "${snapshot.voltageMicroVolts}\n")
            writeSysfsFile(File(batDir, "temp"), "${snapshot.tempDeciC}\n")
            writeSysfsFile(
                File(batDir, "uevent"),
                buildString {
                    appendLine("POWER_SUPPLY_NAME=BAT0")
                    appendLine("POWER_SUPPLY_TYPE=Battery")
                    appendLine("POWER_SUPPLY_STATUS=${snapshot.status}")
                    appendLine("POWER_SUPPLY_PRESENT=$presentVal")
                    appendLine("POWER_SUPPLY_CAPACITY=${snapshot.capacityPercent}")
                    appendLine("POWER_SUPPLY_VOLTAGE_NOW=${snapshot.voltageMicroVolts}")
                    appendLine("POWER_SUPPLY_TEMP=${snapshot.tempDeciC}")
                }
            )

            writeSysfsFile(File(acDir, "type"), "Mains\n")
            writeSysfsFile(File(acDir, "online"), "$onlineVal\n")
            writeSysfsFile(
                File(acDir, "uevent"),
                buildString {
                    appendLine("POWER_SUPPLY_NAME=AC")
                    appendLine("POWER_SUPPLY_TYPE=Mains")
                    appendLine("POWER_SUPPLY_ONLINE=$onlineVal")
                }
            )
        }

        private fun writeSysfsFile(file: File, content: String) {
            runCatching {
                file.writeText(content, Charsets.UTF_8)
                file.setReadable(true, false)
            }
        }
    }

    private val lock = Any()
    private var registered = false
    private val powerSupplyRoot = File(rootfsDir, POWER_SUPPLY_REL_DIR)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val snap = parseBatteryIntent(intent) ?: return
            runCatching { writePowerSupplyTree(powerSupplyRoot, snap) }
                .onFailure { Log.w(TAG, "Failed updating power_supply snapshot: ${it.message}") }
        }
    }

    fun start() {
        synchronized(lock) {
            if (registered) return
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val sticky = runCatching {
                ContextCompat.registerReceiver(
                    context.applicationContext,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            }.onFailure {
                Log.w(TAG, "Failed registering battery receiver: ${it.message}")
            }.getOrNull()
            registered = true
            val initial = parseBatteryIntent(sticky)
            if (initial != null) {
                runCatching { writePowerSupplyTree(powerSupplyRoot, initial) }
                    .onFailure { Log.w(TAG, "Failed writing initial power_supply: ${it.message}") }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!registered) return
            registered = false
            runCatching { context.applicationContext.unregisterReceiver(receiver) }
        }
    }
}
