# SensorVault Android 12+ v1.4（无损 FLAC + SQLite WAL + .tar.zst 导出）

## v1.4 核心升级
1. **硬件优先无损 FLAC 音频 (`SafeFlacWriter`)**：按本机硬件真实最大声道数打开（避免 4ch 空声道浪费 50% 体积），优先探测硬件加速 `audio/flac` 编码器，未命中时使用原生 C/NEON `c2.android.flac.encoder`，压缩率约 60%～75%，100% 无损；每 15 分钟自动切片并在 SQLite `audio_segments` 表登记起止时间戳与编码器信息。
2. **多线程安全 SQLite WAL 存储 (`SensorDatabase`)**：所有结构化传感器（`imu_samples`, `locations`, `gnss_rf`, `wifi_scans`, `ble_scans`, `bt_classic`, `cellular_rf`, `audio_segments`）经不可变 `DbRecord` 进入有界队列（容量 8192），由单一 `SensorDbWriter` 线程每 1 秒或 256 条批量事务落盘（`WAL + synchronous=NORMAL`），无忙等待、无跨线程覆盖、无 OOM。
3. **一键流式 `.tar.zst` 导出 (`SessionExporter`)**：自动执行 `PRAGMA wal_checkpoint(TRUNCATE)` 合并 WAL 后，使用 `zstd-jni` + `commons-compress` 64KB 固定缓冲流式打包，直接写入 `Download/SensorVault/<session>.tar.zst` 并弹出系统分享面板。
4. **无 GPS 室内定位增强 (`LocationCollector`)**：默认使用 `FUSED_PROVIDER`（融合 Wi-Fi/基站/惯导）+ 零额外功耗 `PASSIVE_PROVIDER`。
