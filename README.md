# SensorVault Android 12+ 多传感器 / 多麦克风 / 全频段射频扫频工程 (v1.3)

## 1. 全频段射频扫频采集项

- **蜂窝射频 (`wireless/cellular_rf_*.csv`)**：
  - **多卡全邻区扫描**：遍历所有激活 SIM 卡槽，同时采集已注册服务小区与周边全部未连接邻区（`registered=false`），记录 `MCC/MNC`、`TAC/LAC`、`CI/NCI`、`PCI/PSC`、频点号（`ARFCN / UARFCN / EARFCN / NRARFCN`）、带宽/频段号以及 `RSRP / RSRQ / SINR`。
  - **跨运营商全制式主动扫频 (`TelephonyManager.requestNetworkScan`)**：在主界面开启“全频段主动扫频”后，主动调度基带扫描 5G NR (`NGRAN`)、4G LTE (`EUTRAN`)、3G (`UTRAN`)、2G (`GERAN`) 全部 PLMN 基站；若部分 ROM 限制该特权接口则自动无缝回退至多卡邻区轮询。
- **Wi-Fi 2.4 / 5 / 6 GHz (`wireless/wifi_*.csv`)**：全信道 AP 扫描，记录 `freq_mhz`、`center_freq0/1`、`channel_width`（20/40/80/160MHz）、`wifi_standard`（Wi-Fi 4/5/6/6E）与加密能力。
- **BLE + 经典蓝牙 (`wireless/ble_*.csv` & `wireless/bt_classic_*.csv`)**：2.4 GHz BLE 间歇扫描（含 PHY、TxPower、厂商 ID）与低频经典蓝牙设备发现。
- **GNSS L 波段卫星射频 (`location/gnss_rf_*.csv`)**：记录 GPS / 北斗 / Galileo / GLONASS / QZSS 各可见卫星的精确载波频率（L1/L5/B1/B2a/E1 等，单位 Hz）、载噪比 `cn0_dbhz`、基带载噪比与仰角/方位角。

> 注：手机基带硬件不向 Android 应用开放任意连续频谱的原始 I/Q 瀑布图扫频（即使 Root 亦受限于基带固件，若需任意频段原始频谱分析需外接 USB OTG RTL-SDR 硬件或使用厂商私有 diag 抓包工具）。

## 2. 一键云编译 APK

推送解压后的 `SensorVaultAndroid` 目录至 GitHub 仓库，在 **Actions** 运行 `Build Android 12 Debug APK` 即可下载 `app-debug.apk`。
