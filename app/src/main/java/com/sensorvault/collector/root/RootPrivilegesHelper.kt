package com.sensorvault.collector.root

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object RootPrivilegesHelper {

    private const val TAG = "RootPrivilegesHelper"
    private const val KEY_FULL_GNSS = "enable_gnss_raw_meas_full_tracking"

    data class RootResult(
        val success: Boolean,
        val summary: String
    )

    fun applyFullSetup(context: Context, disableWifiThrottle: Boolean = true): RootResult {
        val pkg = context.packageName
        val pid = Process.myPid()

        val cmds = buildList {
            add("pm grant $pkg android.permission.RECORD_AUDIO")
            add("pm grant $pkg android.permission.ACCESS_FINE_LOCATION")
            add("pm grant $pkg android.permission.ACCESS_COARSE_LOCATION")
            add("pm grant $pkg android.permission.ACCESS_BACKGROUND_LOCATION")
            add("pm grant $pkg android.permission.BLUETOOTH_SCAN")
            add("pm grant $pkg android.permission.BLUETOOTH_CONNECT")
            add("pm grant $pkg android.permission.READ_PHONE_STATE")

            add("cmd appops set $pkg RUN_IN_BACKGROUND allow")
            add("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow")
            add("cmd appops set $pkg RECORD_AUDIO allow")
            add("cmd appops set $pkg FINE_LOCATION allow")
            add("cmd appops set $pkg COARSE_LOCATION allow")
            add("cmd appops set $pkg WAKE_LOCK allow")
            add("cmd appops set $pkg SCHEDULE_EXACT_ALARM allow")
            add("cmd appops set $pkg START_FOREGROUND allow")

            add("dumpsys deviceidle whitelist +$pkg")
            add("am set-standby-bucket $pkg active")

            if (disableWifiThrottle) {
                add("settings put global wifi_scan_throttle_enabled 0")
            }
            // BLE: force low-latency background mode and keep the scan-always flag.
            // Screen-off unfiltered scans are still blocked by Android's ScanManager;
            // the collector uses a non-empty ScanFilter for screen-off scans.
            add("settings put global ble_scan_background_mode 2")
            add("settings put global ble_scan_low_latency_interval_ms 100")
            add("settings put global ble_scan_low_latency_window_ms 100")
            add("settings put global ble_scan_always_enabled 1")
            add("settings put global $KEY_FULL_GNSS 1")
            add("echo -900 > /proc/$pid/oom_score_adj")
        }

        val res = runSuBatch(cmds)
        return if (res.success) {
            val gnssRes = enableFullGnssMeasurements()
            RootResult(true, "${res.summary} | ${gnssRes.summary}")
        } else {
            res
        }
    }

    fun enableFullGnssMeasurements(): RootResult {
        val script = "settings put global $KEY_FULL_GNSS 1 && settings get global $KEY_FULL_GNSS"
        return try {
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }.trim()
            val finished = proc.waitFor(8, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return RootResult(false, "SU 开启全量 GNSS 超时（请检查授权弹窗）")
            }
            val code = proc.exitValue()
            if (code == 0 && out.lines().lastOrNull()?.trim() == "1") {
                RootResult(true, "SU 已强制开启全量 GNSS 观测（读回=1）")
            } else {
                RootResult(false, "SU 未能开启全量 GNSS (code=$code, out=${out.take(80)})")
            }
        } catch (t: Throwable) {
            RootResult(false, "SU 不可用，无法写入全量 GNSS 设置: ${t.message}")
        }
    }

    fun maintainProcessPriority(context: Context): RootResult {
        val pkg = context.packageName
        val pid = Process.myPid()
        val cmds = listOf(
            "dumpsys deviceidle whitelist +$pkg",
            "am set-standby-bucket $pkg active",
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "echo -900 > /proc/$pid/oom_score_adj"
        )
        return runSuBatch(cmds)
    }

    private fun runSuBatch(commands: List<String>): RootResult {
        val script = commands.joinToString("; ")
        return try {
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return RootResult(false, "su 执行超时（请检查 Magisk/KernelSU 弹窗授权）")
            }
            val code = proc.exitValue()
            if (code == 0) {
                RootResult(true, "su 配置成功 (PID=${Process.myPid()}, oom_score_adj=-900)")
            } else {
                Log.w(TAG, "su exited with code=$code: $out")
                RootResult(false, "su 返回码=$code: ${out.take(120)}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "su execution failed: ${t.message}")
            RootResult(false, "无法调用 su：${t.message}")
        }
    }
}
