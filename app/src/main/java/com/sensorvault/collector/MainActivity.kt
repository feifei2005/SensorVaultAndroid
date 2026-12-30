package com.sensorvault.collector

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sensorvault.collector.collectors.MultiMicRecorder
import com.sensorvault.collector.config.CollectorPrefs
import com.sensorvault.collector.config.MicCaptureMode
import com.sensorvault.collector.databinding.ActivityMainBinding
import com.sensorvault.collector.root.PrivilegedModeHelper
import com.sensorvault.collector.root.RootPrivilegesHelper
import rikka.shizuku.Shizuku
import com.sensorvault.collector.service.CollectorSnapshot
import com.sensorvault.collector.service.CollectorState
import com.sensorvault.collector.service.SensorCollectorService
import com.sensorvault.collector.storage.SessionExporter
import com.sensorvault.collector.storage.SessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var uiTimerJob: Job? = null

    private val basePermissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.BLUETOOTH_SCAN)
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    private val requestPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionChecklist()
        if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) &&
            !hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        ) {
            promptBackgroundLocationUpgrade()
        }
    }

    private val requestBgLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissionChecklist()
        if (!granted) {
            Toast.makeText(this, "尚未设为“始终允许”，熄屏后定位/Wi-Fi/基站可能中断", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        restoreUiPrefs()
        setupListeners()
        observeStateLifecycleAware()
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermListener) }
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { reqCode, grantResult ->
        if (reqCode == PrivilegedModeHelper.SHIZUKU_REQ_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                runShizukuSetupNow()
            } else {
                binding.tvRootStatus.text = "提权配置状态: Shizuku 授权被拒绝"
            }
            refreshPrivilegedChannels()
        }
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermListener) }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionChecklist()
        refreshPrivilegedChannels()
    }

    private fun refreshPrivilegedChannels() {
        lifecycleScope.launch {
            val st = withContext(Dispatchers.IO) { PrivilegedModeHelper.probeStatus(this@MainActivity) }
            val sText = when {
                st.shizukuAlive && st.shizukuGranted -> "✅ Shizuku 已授权 (uid=${st.shizukuUid})"
                st.shizukuAlive -> "⚠️ Shizuku 运行中（待授权）"
                else -> "⚪ Shizuku 未启动"
            }
            val dText = when {
                st.dhizukuAvailable && st.dhizukuGranted -> "✅ Dhizuku 已授权"
                st.dhizukuAvailable -> "⚠️ Dhizuku 可用（待授权）"
                else -> "⚪ Dhizuku 未激活"
            }
            binding.tvPrivChannels.text = "$sText\n$dText"
        }
    }

    private fun runShizukuSetupNow() {
        binding.tvRootStatus.text = "提权配置状态: 正在通过 Shizuku 配置..."
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { PrivilegedModeHelper.applyShizukuSetup(this@MainActivity) }
            binding.tvRootStatus.text = "提权配置状态: ${res.summary}"
            refreshPermissionChecklist()
            refreshPrivilegedChannels()
        }
    }

    private fun runDhizukuSetupNow() {
        binding.tvRootStatus.text = "提权配置状态: 正在通过 Dhizuku 配置..."
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { PrivilegedModeHelper.applyDhizukuSetup(this@MainActivity) }
            binding.tvRootStatus.text = "提权配置状态: ${res.summary}"
            refreshPermissionChecklist()
            refreshPrivilegedChannels()
        }
    }

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun restoreUiPrefs() {
        when (CollectorPrefs.getMicMode(this)) {
            MicCaptureMode.MULTI_CHANNEL_RAW -> binding.rbMultiChannel.isChecked = true
            MicCaptureMode.AUTO_CONCURRENT_THEN_MULTICHANNEL -> binding.rbAuto.isChecked = true
            MicCaptureMode.MULTI_DEVICE_CONCURRENT -> binding.rbMultiDevice.isChecked = true
        }
        binding.switchFlac.isChecked = CollectorPrefs.isUseFlacEnabled(this)
        binding.switchRootMode.isChecked = CollectorPrefs.isRootKeepAliveEnabled(this)
        binding.switchFullBandRf.isChecked = CollectorPrefs.isFullBandRfSweepEnabled(this)
    }

    private fun setupListeners() {
        binding.rgMicMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbMultiDevice -> MicCaptureMode.MULTI_DEVICE_CONCURRENT
                R.id.rbAuto -> MicCaptureMode.AUTO_CONCURRENT_THEN_MULTICHANNEL
                else -> MicCaptureMode.MULTI_CHANNEL_RAW
            }
            CollectorPrefs.setMicMode(this, mode)
        }

        binding.switchFlac.setOnCheckedChangeListener { _, isChecked ->
            CollectorPrefs.setUseFlac(this, isChecked)
        }

        binding.switchFullBandRf.setOnCheckedChangeListener { _, isChecked ->
            CollectorPrefs.setFullBandRfSweep(this, isChecked)
        }

        binding.switchRootMode.setOnCheckedChangeListener { _, isChecked ->
            CollectorPrefs.setRootKeepAlive(this, isChecked)
        }

        binding.btnExportTarZst.setOnClickListener {
            exportLatestSession()
        }

        binding.btnRootSetup.setOnClickListener {
            binding.tvRootStatus.text = "提权配置状态: 正在调用 su 配置..."
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    RootPrivilegesHelper.applyFullSetup(this@MainActivity, disableWifiThrottle = true)
                }
                binding.tvRootStatus.text = "提权配置状态: ${res.summary}"
                if (res.success) {
                    binding.switchRootMode.isChecked = true
                    CollectorPrefs.setRootKeepAlive(this@MainActivity, true)
                }
                refreshPermissionChecklist()
                refreshPrivilegedChannels()
            }
        }

        binding.btnShizukuSetup.setOnClickListener {
            val st = PrivilegedModeHelper.probeStatus(this)
            when {
                !st.shizukuAlive -> {
                    binding.tvRootStatus.text = "提权配置状态: 未检测到运行中的 Shizuku，请先在 Shizuku App 内通过无线调试启动"
                }
                !st.shizukuGranted -> {
                    binding.tvRootStatus.text = "提权配置状态: 正在请求 Shizuku 授权..."
                    PrivilegedModeHelper.requestShizukuPermission()
                }
                else -> runShizukuSetupNow()
            }
        }

        binding.btnDhizukuSetup.setOnClickListener {
            binding.tvRootStatus.text = "提权配置状态: 正在检测并请求 Dhizuku 授权..."
            PrivilegedModeHelper.requestDhizukuPermission(this) { granted ->
                runOnUiThread {
                    if (granted) {
                        runDhizukuSetupNow()
                    } else {
                        binding.tvRootStatus.text = "提权配置状态: Dhizuku 未激活或授权被拒绝"
                        refreshPrivilegedChannels()
                    }
                }
            }
        }

        binding.btnStart.setOnClickListener { handleStartClick() }
        binding.btnStop.setOnClickListener { SensorCollectorService.stopService(this) }
        binding.btnPermissions.setOnClickListener { requestPermLauncher.launch(basePermissions) }
        binding.btnBgLocation.setOnClickListener { requestBackgroundLocationStep() }
        binding.btnBatteryOpt.setOnClickListener { requestIgnoreBatteryOptimization() }
        binding.btnExactAlarm.setOnClickListener { requestExactAlarmSetting() }

        binding.btnDetectMics.setOnClickListener {
            val summary = MultiMicRecorder.probeHardwareSummary(this)
            AlertDialog.Builder(this)
                .setTitle("物理麦克风与 FLAC 编码器探测")
                .setMessage(summary)
                .setPositiveButton("确定", null)
                .show()
        }
    }

    private fun exportLatestSession() {
        val targetDir = CollectorPrefs.getLastSessionDir(this)?.let { File(it) }?.takeIf { it.exists() }
            ?: SessionManager.getLatestSessionDir(this)
        if (targetDir == null) {
            Toast.makeText(this, "未找到可导出的采集会话，请先开始并停止一次采集", Toast.LENGTH_LONG).show()
            return
        }
        binding.btnExportTarZst.isEnabled = false
        binding.tvExportStatus.text = "导出状态: 正在以 Zstd 压缩 ${targetDir.name}..."

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { SessionExporter.exportSessionToTarZst(this@MainActivity, targetDir, zstdLevel = 3) }
            }
            binding.btnExportTarZst.isEnabled = true
            result.onSuccess { res ->
                val mb = res.compressedBytes / (1024.0 * 1024.0)
                val destInfo = res.downloadsDisplayName ?: res.archiveFile.absolutePath
                binding.tvExportStatus.text = String.format(
                    Locale.US,
                    "导出成功: %.2f MB (%d 文件) -> %s",
                    mb, res.fileCount, destInfo
                )
                shareArchive(res.archiveFile)
            }.onFailure { err ->
                binding.tvExportStatus.text = "导出失败: ${err.message}"
                Toast.makeText(this@MainActivity, "导出失败: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun shareArchive(file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zstd"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "分享 .tar.zst 采集归档"))
        }
    }

    private fun handleStartClick() {
        if (!hasPerm(Manifest.permission.RECORD_AUDIO) || !hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) {
            Toast.makeText(this, "请先授予录音与“精确位置”权限（或点击一键 su 授权）", Toast.LENGTH_LONG).show()
            requestPermLauncher.launch(basePermissions)
            return
        }
        if (!hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            AlertDialog.Builder(this)
                .setTitle("定位权限仅为“仅在使用中允许”")
                .setMessage(
                    "Android 12 要求定位设为“始终允许”，否则熄屏或后台恢复后定位、Wi-Fi 扫描与基站采集可能被系统拦截或返回空值。可直接点击主界面的“一键 su 授权”或手动前往系统设置升级。"
                )
                .setPositiveButton("去设为“始终允许”") { _, _ -> requestBackgroundLocationStep() }
                .setNegativeButton("仍要开始") { _, _ -> SensorCollectorService.startService(this) }
                .show()
            return
        }
        SensorCollectorService.startService(this)
    }

    private fun promptBackgroundLocationUpgrade() {
        AlertDialog.Builder(this)
            .setTitle("需要升级为“始终允许”")
            .setMessage("已获取前台精确定位。为保证熄屏后正常采集定位、Wi-Fi 与蜂窝基站，请在下一页选择“始终允许”。")
            .setPositiveButton("前往设置") { _, _ -> requestBackgroundLocationStep() }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun requestBackgroundLocationStep() {
        if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) {
            Toast.makeText(this, "Android 12 需先完成步骤 1 授予“精确位置”，才能升级为“始终允许”", Toast.LENGTH_LONG).show()
            requestPermLauncher.launch(basePermissions)
            return
        }
        if (hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            Toast.makeText(this, "已获得“始终允许”后台定位权限", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            requestBgLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }.onFailure {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "已在电池优化白名单中", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun requestExactAlarmSetting() {
        val am = getSystemService(AlarmManager::class.java)
        if (am.canScheduleExactAlarms()) {
            Toast.makeText(this, "已允许精确闹钟", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
        }.onFailure {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun refreshPermissionChecklist() {
        val pm = getSystemService(PowerManager::class.java)
        val am = getSystemService(AlarmManager::class.java)

        val micOk = hasPerm(Manifest.permission.RECORD_AUDIO)
        val fineOk = hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarseOk = hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)
        val bgLocOk = hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val bleOk = hasPerm(Manifest.permission.BLUETOOTH_SCAN) && hasPerm(Manifest.permission.BLUETOOTH_CONNECT)
        val phoneOk = hasPerm(Manifest.permission.READ_PHONE_STATE)
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        val alarmOk = am.canScheduleExactAlarms()

        val locDesc = when {
            fineOk && bgLocOk -> "✅ 精确定位 + 始终允许"
            fineOk -> "⚠️ 仅使用中允许（可用一键 su 或按钮 2 升级）"
            coarseOk -> "❌ 仅为模糊定位（Wi-Fi/基站将无法采集，请改精确位置）"
            else -> "❌ 未授予"
        }

        binding.tvPermChecklist.text = buildString {
            appendLine("${if (micOk) "✅" else "❌"} 录音权限 (多麦克风)")
            appendLine("定位权限: $locDesc")
            appendLine("${if (bleOk) "✅" else "❌"} 蓝牙扫描/连接 (BLE + 经典蓝牙)")
            appendLine("${if (phoneOk) "✅" else "❌"} 电话状态 (多卡蜂窝扫频)")
            appendLine("${if (batteryOk) "✅" else "⚠️"} 忽略电池优化 (防 Doze 休眠)")
            append("${if (alarmOk) "✅" else "⚠️"} 精确闹钟权限 (异常恢复)")
        }
    }

    private fun observeStateLifecycleAware() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CollectorState.snapshot.collect { snap ->
                    renderSnapshot(snap)
                    uiTimerJob?.cancel()
                    if (snap.isRunning) {
                        uiTimerJob = launch {
                            while (isActive) {
                                delay(1000L)
                                renderSnapshot(CollectorState.snapshot.value)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderSnapshot(snap: CollectorSnapshot) {
        if (snap.isRunning) {
            binding.tvStatus.text = "状态：后台采集中"
            binding.tvStatus.setTextColor(getColor(R.color.status_active))
            val sec = ((System.currentTimeMillis() - snap.startTimeMs) / 1000).coerceAtLeast(0)
            val mb = snap.bytesWritten / (1024.0 * 1024.0)
            val freeStr = if (snap.freeSpaceMb >= 0) "${snap.freeSpaceMb} MB" else "-"
            binding.tvStats.text = String.format(
                Locale.US,
                "运行时间: %02d:%02d:%02d\n已写入: %.2f MB (剩余空间: %s)\n会话目录: %s",
                sec / 3600, (sec % 3600) / 60, sec % 60, mb, freeStr, snap.sessionPath
            )
        } else {
            binding.tvStatus.text = "状态：空闲"
            binding.tvStatus.setTextColor(getColor(R.color.status_idle))
        }
        binding.tvMicInfo.text = "麦克风状态: ${snap.micStatus}"
        binding.tvGnssStatus.text = "GNSS / SU 状态: ${snap.gnssStatus}"
    }
}
