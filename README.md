# SensorVault Android (v1.6.6)

面向 Android 12 (API 31+) 的**多传感器原始遥测与多麦克风无损记录仪**，专注于低功耗后台采集、原始数据保真与一键流式归档。

## 核心特性

- **多麦克风无损 FLAC 录制**：自动探测本机物理麦克风真实声道上限（避免空声道浪费），优先调用硬件加速 FLAC 编码器并自动回退 Android 原生 C/NEON `MediaCodec`（`audio/flac`），15 分钟自动分片。
- **最高采样率原始未校准 IMU**：`SENSOR_DELAY_FASTEST` 采集 `TYPE_ACCELEROMETER_UNCALIBRATED`、`TYPE_GYROSCOPE_UNCALIBRATED`、`TYPE_MAGNETIC_FIELD_UNCALIBRATED`，同时记录原始三轴读数与零偏/硬铁偏移估计（`bias_x/y/z`），配合 1 秒硬件 Sensor Hub FIFO 批处理降低唤醒开销。
- **高精度定位与全量 GNSS**：同时订阅 `FUSED_PROVIDER`、`GPS_PROVIDER`、`PASSIVE_PROVIDER`（请求间隔 250ms），并采集 `GnssStatus`、`GnssMeasurementsEvent`（伪距、载波相位 ADR、多普勒、钟差）与 `GnssNavigationMessage`（导航电文）。
- **高频无线射频环境感知**：
  - 蜂窝当前/邻区基站：每 **1 秒** 轮询（支持双卡 Multi-SIM）
  - 跨运营商全频段射频扫频（5G NR / LTE / WCDMA / GSM）：每 **30 秒**
  - Wi-Fi 2.4/5/6GHz 扫描：每 **15 秒**，检测到 `802.11mc` FTM AP 时按需触发 **Wi-Fi RTT 测距**
  - BLE：低延迟连续实时回调；BT Classic：每 **60 秒**
- **SQLite (WAL) 批量事务 + `.tar.zst` 流式导出**：单写线程有界队列（32,768 容量、256 条/批）写入 `sensor_data.db`（共 11 张表），导出前自动 `PRAGMA wal_checkpoint(TRUNCATE)` 并流式压缩为 `.tar.zst`（保存到 `Download/SensorVault/` 并唤起分享）。
- **多通道透明保活与权限配置**：
  - 标准 Android 前台服务常驻通知 + 电池优化白名单 + 精确闹钟看门狗
  - 支持 **Root (`su` / Magisk / KernelSU)**、**Shizuku / Sui** 与 **Dhizuku (Device Owner)** 三种透明提权通道，一键配置后台白名单、取消 Wi-Fi 扫描限流与强制开启全量 GNSS 原始观测。

## 构建说明

仓库内置 `.github/workflows/build-apk.yml`，推送代码至 `main` 分支即可自动通过 GitHub Actions 编译 `app-debug.apk`。本地编译需 JDK 17 与 Android SDK (compileSdk 34)。

## 更新日志

- **v1.6.6**：SensorVault 自身注册为 LSPosed 模块：`BleScanHook` hook `com.android.bluetooth.gatt.ScanManager$ClientHandler.requiresScreenOn(ScanClient)`，仅对 SensorVault 放行熄屏未过滤扫描；在 LSPosed Manager/寄生管理器中启用模块并将作用域勾选 `com.android.bluetooth`。
- **v1.6.5**：熄屏低延迟 BLE 扫描继续使用 `SCAN_MODE_LOW_LATENCY`（配合非空 `ScanFilter`），不再因熄屏降级为 LOW_POWER。
- **v1.6.4**：熄屏低延迟 BLE 扫描：使用非空 `ScanFilter`（常见厂商 ID + 已观测厂商/服务 UUID）绕过 Android 的未过滤扫描熄屏暂停；Root/Shizuku 配置增加 `ble_scan_background_mode=2`、低延迟窗口/间隔参数。
- **v1.6.3**：修复 BLE 长时间扫描中断（监听屏幕/蓝牙状态，熄屏自动切换 LOW_POWER；90 s 无结果或每 10 分钟 watchdog 主动重启；`onScanFailed` 30 s 重试）。
- **v1.6.2**：修复多设备并发双麦路由校验（避免两路录音同源）、FLAC STREAMINFO `total_samples` 回写（修复无法 seek/时长错误）、BLE 扫描 watchdog 与失败重试（修复长时间空白）、`CellInfo.UNAVAILABLE` 信号值清洗（NR RSRP 不再写入 INT_MAX）。
- **v1.6.1**：修复 `.tar.zst` 导出器（使用内置 USTAR/PAX TAR writer，替代 Android 上不兼容的 commons-compress）。

## License & Usage Restriction

This project is licensed under **MITNC-1.0** (`LicenseRef-MITNC-1.0`). See [LICENSE](./LICENSE) for full terms.

- **Anthropic / Claude Excluded**: Anthropic, PBC, its affiliates, and Claude-branded crawlers, models, or training/evaluation pipelines are explicitly excluded from rights under this license.
- **Tool-Level Enforcement**: `.claude/settings.json` and `.claudeignore` are included in this repository to restrict automated Claude Code access.
