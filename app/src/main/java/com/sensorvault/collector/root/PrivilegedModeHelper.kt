package com.sensorvault.collector.root

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.util.Log
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuRequestPermissionListener
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Unified transparent privileged setup helper supporting Root (su), Shizuku/Sui, and Dhizuku.
 */
object PrivilegedModeHelper {

    private const val TAG = "PrivilegedModeHelper"
    const val SHIZUKU_REQ_CODE = 10086
    private const val KEY_FULL_GNSS = "enable_gnss_raw_meas_full_tracking"

    data class ChannelStatus(
        val shizukuAlive: Boolean,
        val shizukuGranted: Boolean,
        val shizukuUid: Int,
        val dhizukuAvailable: Boolean,
        val dhizukuGranted: Boolean
    )

    fun probeStatus(context: Context): ChannelStatus {
        val sAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val sGranted = if (sAlive) {
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
        } else false
        val sUid = if (sAlive) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1

        val dInit = runCatching { Dhizuku.init(context) }.getOrDefault(false)
        val dAvail = dInit
        val dGranted = if (dAvail) {
            runCatching { Dhizuku.isPermissionGranted() }.getOrDefault(false)
        } else false

        return ChannelStatus(sAlive, sGranted, sUid, dAvail, dGranted)
    }

    fun requestShizukuPermission(): Boolean {
        return try {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
            Shizuku.requestPermission(SHIZUKU_REQ_CODE)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "requestShizukuPermission failed: ${t.message}")
            false
        }
    }

    fun requestDhizukuPermission(context: Context, onResult: (Boolean) -> Unit) {
        try {
            if (!Dhizuku.init(context)) {
                onResult(false)
                return
            }
            if (Dhizuku.isPermissionGranted()) {
                onResult(true)
                return
            }
            Dhizuku.requestPermission(object : DhizukuRequestPermissionListener() {
                override fun onRequestPermission(grantResult: Int) {
                    onResult(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "requestDhizukuPermission failed: ${t.message}")
            onResult(false)
        }
    }

    private fun buildNonRootShellCommands(context: Context): List<String> {
        val pkg = context.packageName
        return listOf(
            "pm grant $pkg android.permission.RECORD_AUDIO",
            "pm grant $pkg android.permission.ACCESS_FINE_LOCATION",
            "pm grant $pkg android.permission.ACCESS_COARSE_LOCATION",
            "pm grant $pkg android.permission.ACCESS_BACKGROUND_LOCATION",
            "pm grant $pkg android.permission.BLUETOOTH_SCAN",
            "pm grant $pkg android.permission.BLUETOOTH_CONNECT",
            "pm grant $pkg android.permission.READ_PHONE_STATE",
            "cmd appops set $pkg RUN_IN_BACKGROUND allow",
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "cmd appops set $pkg RECORD_AUDIO allow",
            "cmd appops set $pkg FINE_LOCATION allow",
            "cmd appops set $pkg COARSE_LOCATION allow",
            "cmd appops set $pkg WAKE_LOCK allow",
            "cmd appops set $pkg SCHEDULE_EXACT_ALARM allow",
            "cmd appops set $pkg START_FOREGROUND allow",
            "dumpsys deviceidle whitelist +$pkg",
            "am set-standby-bucket $pkg active",
            "settings put global wifi_scan_throttle_enabled 0",
            "settings put global ble_scan_background_mode 2",
            "settings put global ble_scan_low_latency_interval_ms 100",
            "settings put global ble_scan_low_latency_window_ms 100",
            "settings put global ble_scan_always_enabled 1",
            "settings put global $KEY_FULL_GNSS 1"
        )
    }

    fun applyShizukuSetup(context: Context): RootPrivilegesHelper.RootResult {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            return RootPrivilegesHelper.RootResult(false, "未检测到运行中的 Shizuku 服务，请先启动 Shizuku")
        }
        if (runCatching { Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED }.getOrDefault(true)) {
            return RootPrivilegesHelper.RootResult(false, "尚未获得 Shizuku 授权")
        }
        val cmds = buildNonRootShellCommands(context).toMutableList()
        if (runCatching { Shizuku.getUid() == 0 }.getOrDefault(false)) {
            cmds.add("echo -900 > /proc/${Process.myPid()}/oom_score_adj")
        }
        val script = cmds.joinToString("; ")
        return runShizukuShell(script, "Shizuku")
    }

    fun applyDhizukuSetup(context: Context): RootPrivilegesHelper.RootResult {
        if (!runCatching { Dhizuku.init(context) }.getOrDefault(false)) {
            return RootPrivilegesHelper.RootResult(false, "未检测到可用的 Dhizuku (Device Owner) 服务")
        }
        if (!runCatching { Dhizuku.isPermissionGranted() }.getOrDefault(false)) {
            return RootPrivilegesHelper.RootResult(false, "尚未获得 Dhizuku 授权")
        }
        val script = buildNonRootShellCommands(context).joinToString("; ")
        return runDhizukuShell(script, "Dhizuku")
    }

    fun enableFullGnssAuto(context: Context): RootPrivilegesHelper.RootResult {
        // 1. Try Root su first
        val suRes = RootPrivilegesHelper.enableFullGnssMeasurements()
        if (suRes.success) return suRes

        // 2. Fallback to Shizuku if granted
        val st = probeStatus(context)
        val cmd = "settings put global $KEY_FULL_GNSS 1 && settings get global $KEY_FULL_GNSS"
        if (st.shizukuAlive && st.shizukuGranted) {
            val sRes = runShizukuShell(cmd, "Shizuku")
            if (sRes.success) {
                return RootPrivilegesHelper.RootResult(true, "Shizuku 已强制开启全量 GNSS 观测")
            }
        }

        // 3. Fallback to Dhizuku if granted
        if (st.dhizukuAvailable && st.dhizukuGranted) {
            val dRes = runDhizukuShell(cmd, "Dhizuku")
            if (dRes.success) {
                return RootPrivilegesHelper.RootResult(true, "Dhizuku 已强制开启全量 GNSS 观测")
            }
        }

        return RootPrivilegesHelper.RootResult(false, "未开启全量 GNSS（Root/Shizuku/Dhizuku 均未授权）")
    }

    private fun runShizukuShell(script: String, label: String): RootPrivilegesHelper.RootResult {
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val proc = method.invoke(null, arrayOf("sh", "-c", script), null, null) as java.lang.Process
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }.trim()
            val err = BufferedReader(InputStreamReader(proc.errorStream)).use { it.readText() }.trim()
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return RootPrivilegesHelper.RootResult(false, "$label 执行超时")
            }
            val code = proc.exitValue()
            if (code == 0) {
                RootPrivilegesHelper.RootResult(true, "$label 权限、白名单与全量 GNSS 配置成功")
            } else {
                val msg = (err.ifBlank { out }).take(120)
                RootPrivilegesHelper.RootResult(false, "$label 返回码=$code: $msg")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "$label shell failed: ${t.message}")
            RootPrivilegesHelper.RootResult(false, "$label 执行异常: ${t.message}")
        }
    }

    private fun runDhizukuShell(script: String, label: String): RootPrivilegesHelper.RootResult {
        return try {
            val proc = Dhizuku.newProcess(arrayOf("sh", "-c", script), null, null)
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }.trim()
            val err = BufferedReader(InputStreamReader(proc.errorStream)).use { it.readText() }.trim()
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroy()
                return RootPrivilegesHelper.RootResult(false, "$label 执行超时")
            }
            val code = proc.exitValue()
            if (code == 0) {
                RootPrivilegesHelper.RootResult(true, "$label (Device Owner) 白名单与 GNSS 配置成功")
            } else {
                val msg = (err.ifBlank { out }).take(120)
                RootPrivilegesHelper.RootResult(false, "$label 返回码=$code: $msg")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "$label shell failed: ${t.message}")
            RootPrivilegesHelper.RootResult(false, "$label 执行异常: ${t.message}")
        }
    }
}
