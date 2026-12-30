package com.sensorvault.collector.collectors

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.telephony.AccessNetworkConstants
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import android.telephony.NetworkScan
import android.telephony.NetworkScanRequest
import android.telephony.RadioAccessSpecifier
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.telephony.TelephonyScanManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.sensorvault.collector.config.CollectorConfig
import com.sensorvault.collector.storage.RotatingCsvWriter
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Multi-Band RF & Wireless Environment Collector (event/timer-driven, zero busy-wait):
 * 1) Cellular Multi-SIM Neighbor + Full-Band Active Modem Scan (5G NR / LTE / WCDMA / GSM):
 *    Captures serving + neighbor + cross-carrier towers with ARFCN/EARFCN/NRARFCN, MCC/MNC,
 *    TAC/LAC, PCI, RSRP, RSRQ, SINR.
 * 2) Wi-Fi 2.4 / 5 / 6 GHz full channel scan (centerFreq0/1, bandwidth, Wi-Fi standard, capabilities).
 * 3) BLE 2.4 GHz duty-cycled scan (PHY, TxPower, manufacturer IDs).
 * 4) Optional Bluetooth Classic inquiry sweep (when full-band RF sweep is enabled).
 */
class WirelessCollector(
    private val context: Context,
    sessionDir: File,
    private val config: CollectorConfig,
    totalBytesCounter: AtomicLong
) {
    companion object {
        private const val TAG = "WirelessCollector"
    }

    private val wirelessDir = File(sessionDir, "wireless").apply { mkdirs() }
    private val wifiWriter = RotatingCsvWriter(
        wirelessDir,
        "wifi",
        "wall_time_ms,bssid,ssid,rssi_dbm,freq_mhz,center_freq0_mhz,center_freq1_mhz,channel_width,wifi_standard,capabilities,timestamp_us",
        rotateMinutes = config.csvRotateMinutes,
        totalBytesCounter = totalBytesCounter
    )
    private val bleWriter = RotatingCsvWriter(
        wirelessDir,
        "ble",
        "wall_time_ms,mac,name,rssi_dbm,tx_power,primary_phy,connectable,mfr_ids",
        rotateMinutes = config.csvRotateMinutes,
        totalBytesCounter = totalBytesCounter
    )
    private val btClassicWriter = RotatingCsvWriter(
        wirelessDir,
        "bt_classic",
        "wall_time_ms,mac,name,rssi_dbm,device_type",
        rotateMinutes = config.csvRotateMinutes,
        totalBytesCounter = totalBytesCounter
    )
    private val cellWriter = RotatingCsvWriter(
        wirelessDir,
        "cellular_rf",
        "wall_time_ms,source,sub_id,rat,registered,mcc,mnc,tac_or_lac,cid_or_nci,pci_or_psc,channel_arfcn,bw_khz_or_bands,rsrp_or_dbm,rsrq,sinr,level",
        rotateMinutes = config.csvRotateMinutes,
        totalBytesCounter = totalBytesCounter
    )

    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    private val subscriptionManager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private val cellExecutor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    private var bleScanning = false
    private var activeNetworkScan: NetworkScan? = null
    private var lastBtClassicSweepMs = 0L

    private val wifiReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) return
            if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) return
            val wallMs = System.currentTimeMillis()
            val results = runCatching { wifiManager.scanResults }.getOrDefault(emptyList())
            results.forEach { r ->
                val cleanSsid = (r.SSID ?: "").replace(",", " ").replace("\n", " ")
                val cleanCap = (r.capabilities ?: "").replace(",", ";")
                wifiWriter.writeLine(
                    "$wallMs,${r.BSSID},$cleanSsid,${r.level},${r.frequency},${r.centerFreq0},${r.centerFreq1},${r.channelWidth},${r.wifiStandard},$cleanCap,${r.timestamp}"
                )
            }
        }
    }

    private val btClassicReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_FOUND) return
            @Suppress("DEPRECATION")
            val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
            val name = if (hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) {
                runCatching { dev.name ?: "" }.getOrDefault("")
            } else ""
            val devType = if (hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) {
                runCatching { dev.type }.getOrDefault(-1)
            } else -1
            btClassicWriter.writeLine("${System.currentTimeMillis()},${dev.address},${name.replace(",", " ")},$rssi,$devType")
        }
    }

    private val bleCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val wallMs = System.currentTimeMillis()
            val dev = result.device
            val name = if (hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) {
                runCatching { dev.name ?: "" }.getOrDefault("")
            } else ""
            val mfrSparse = result.scanRecord?.manufacturerSpecificData
            val mfrIds = buildString {
                if (mfrSparse != null) {
                    for (i in 0 until mfrSparse.size()) {
                        if (i > 0) append(';')
                        append("0x").append(mfrSparse.keyAt(i).toString(16))
                    }
                }
            }
            bleWriter.writeLine(
                "$wallMs,${dev.address},${name.replace(",", " ")},${result.rssi},${result.txPower},${result.primaryPhy},${result.isConnectable},$mfrIds"
            )
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "BLE scan failed: code=$errorCode")
            bleScanning = false
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            triggerWifiScan()
            triggerMultiSimCellUpdate()
            triggerBleWindow()
            if (config.enableFullBandRfSweep) {
                triggerBtClassicSweepIfDue()
            }
            handler?.postDelayed(this, config.wirelessScanIntervalMs)
        }
    }

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ht = HandlerThread("WirelessCollectorThread").apply { start() }
        handlerThread = ht
        handler = Handler(ht.looper)

        runCatching {
            context.registerReceiver(wifiReceiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
        }
        if (config.enableFullBandRfSweep) {
            runCatching {
                context.registerReceiver(btClassicReceiver, IntentFilter(BluetoothDevice.ACTION_FOUND))
            }
            startFullBandModemNetworkScan()
        }
        handler?.post(pollRunnable)
    }

    /**
     * Commands the cellular modem to periodically scan all supported bands across
     * 5G NR (NGRAN), 4G LTE (EUTRAN), 3G WCDMA (UTRAN), and 2G GSM (GERAN),
     * discovering cross-carrier base stations beyond the serving network.
     * Fails gracefully on devices/ROMs that restrict TelephonyManager.requestNetworkScan.
     */
    @SuppressLint("MissingPermission")
    private fun startFullBandModemNetworkScan() {
        if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) return
        try {
            val specifiers = arrayOf(
                RadioAccessSpecifier(AccessNetworkConstants.AccessNetworkType.NGRAN, null, null),
                RadioAccessSpecifier(AccessNetworkConstants.AccessNetworkType.EUTRAN, null, null),
                RadioAccessSpecifier(AccessNetworkConstants.AccessNetworkType.UTRAN, null, null),
                RadioAccessSpecifier(AccessNetworkConstants.AccessNetworkType.GERAN, null, null)
            )
            val request = NetworkScanRequest(
                NetworkScanRequest.SCAN_TYPE_PERIODIC,
                specifiers,
                config.fullBandCellScanIntervalSec.coerceIn(5, 300),
                60, // maxSearchTime sec
                true, // incrementalResults
                5, // incrementalResultsPeriodicity sec
                null // null = all PLMNs (cross-carrier)
            )
            activeNetworkScan = telephonyManager.requestNetworkScan(
                request,
                cellExecutor,
                object : TelephonyScanManager.NetworkScanCallback() {
                    override fun onResults(results: MutableList<CellInfo>) {
                        writeCellList("NETSCAN", -1, results)
                    }

                    override fun onError(error: Int) {
                        Log.w(TAG, "Full-band NetworkScan returned error=$error (modem/ROM policy); neighbor cell polling remains active")
                    }

                    override fun onComplete() {
                        Log.i(TAG, "Full-band NetworkScan cycle completed")
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Full-band NetworkScan unavailable on this ROM (${t.message}); using multi-SIM neighbor polling")
        }
    }

    @Suppress("DEPRECATION")
    private fun triggerWifiScan() {
        if (!wifiManager.isWifiEnabled || !hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) return
        runCatching { wifiManager.startScan() }
    }

    @SuppressLint("MissingPermission")
    private fun triggerMultiSimCellUpdate() {
        if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) return

        val subIds = if (hasPerm(Manifest.permission.READ_PHONE_STATE)) {
            runCatching {
                subscriptionManager.activeSubscriptionInfoList?.map { it.subscriptionId }
            }.getOrNull().orEmpty()
        } else emptyList()

        if (subIds.isEmpty()) {
            querySingleTelephony(telephonyManager, -1)
        } else {
            subIds.forEach { subId ->
                val tm = telephonyManager.createForSubscriptionId(subId)
                querySingleTelephony(tm, subId)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun querySingleTelephony(tm: TelephonyManager, subId: Int) {
        runCatching {
            tm.requestCellInfoUpdate(cellExecutor, object : TelephonyManager.CellInfoCallback() {
                override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                    writeCellList("POLL", subId, cellInfo)
                }
            })
        }.onFailure {
            val cached = runCatching { tm.allCellInfo }.getOrDefault(emptyList())
            if (cached != null) writeCellList("CACHED", subId, cached)
        }
    }

    private fun writeCellList(source: String, subId: Int, list: List<CellInfo>) {
        val wallMs = System.currentTimeMillis()
        for (info in list) {
            val line = when (info) {
                is CellInfoLte -> {
                    val id = info.cellIdentity
                    val sig = info.cellSignalStrength
                    "$wallMs,$source,$subId,LTE,${info.isRegistered},${id.mccString ?: ""},${id.mncString ?: ""},${id.tac},${id.ci},${id.pci},${id.earfcn},${id.bandwidth},${sig.rsrp},${sig.rsrq},${sig.rssnr},${sig.level}"
                }
                is CellInfoNr -> {
                    val id = info.cellIdentity as? CellIdentityNr
                    val sig = info.cellSignalStrength as? CellSignalStrengthNr
                    val bands = id?.bands?.joinToString(";") ?: ""
                    "$wallMs,$source,$subId,NR,${info.isRegistered},${id?.mccString ?: ""},${id?.mncString ?: ""},${id?.tac ?: -1},${id?.nci ?: -1},${id?.pci ?: -1},${id?.nrarfcn ?: -1},$bands,${sig?.ssRsrp ?: info.cellSignalStrength.dbm},${sig?.ssRsrq ?: Int.MAX_VALUE},${sig?.ssSinr ?: Int.MAX_VALUE},${info.cellSignalStrength.level}"
                }
                is CellInfoWcdma -> {
                    val id = info.cellIdentity
                    val sig = info.cellSignalStrength
                    "$wallMs,$source,$subId,WCDMA,${info.isRegistered},${id.mccString ?: ""},${id.mncString ?: ""},${id.lac},${id.cid},${id.psc},${id.uarfcn},-1,${sig.dbm},-1,-1,${sig.level}"
                }
                is CellInfoGsm -> {
                    val id = info.cellIdentity
                    val sig = info.cellSignalStrength
                    "$wallMs,$source,$subId,GSM,${info.isRegistered},${id.mccString ?: ""},${id.mncString ?: ""},${id.lac},${id.cid},-1,${id.arfcn},-1,${sig.dbm},-1,-1,${sig.level}"
                }
                else -> continue
            }
            cellWriter.writeLine(line)
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerBleWindow() {
        if (!hasPerm(Manifest.permission.BLUETOOTH_SCAN)) return
        val adapter = btManager.adapter
        if (adapter == null || !adapter.isEnabled) return
        val scanner: BluetoothLeScanner = adapter.bluetoothLeScanner ?: return
        if (bleScanning) return

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()
        runCatching {
            scanner.startScan(null, settings, bleCallback)
            bleScanning = true
            handler?.postDelayed({
                stopBleScan(scanner)
            }, config.bleScanDurationMs)
        }.onFailure {
            Log.w(TAG, "BLE startScan error: ${it.message}")
            bleScanning = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerBtClassicSweepIfDue() {
        if (!hasPerm(Manifest.permission.BLUETOOTH_SCAN)) return
        val now = System.currentTimeMillis()
        if (now - lastBtClassicSweepMs < config.btClassicSweepIntervalMs) return
        val adapter = btManager.adapter ?: return
        if (!adapter.isEnabled || adapter.isDiscovering) return
        lastBtClassicSweepMs = now
        runCatching { adapter.startDiscovery() }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan(scanner: BluetoothLeScanner?) {
        if (!bleScanning) return
        runCatching { scanner?.stopScan(bleCallback) }
        bleScanning = false
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        handler?.removeCallbacksAndMessages(null)
        runCatching { activeNetworkScan?.stopScan() }
        activeNetworkScan = null
        stopBleScan(btManager.adapter?.bluetoothLeScanner)
        runCatching {
            val adapter = btManager.adapter
            if (adapter != null && hasPerm(Manifest.permission.BLUETOOTH_SCAN) && adapter.isDiscovering) {
                adapter.cancelDiscovery()
            }
        }
        runCatching { context.unregisterReceiver(wifiReceiver) }
        runCatching { context.unregisterReceiver(btClassicReceiver) }
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        handler = null
        cellExecutor.shutdownNow()
        wifiWriter.close()
        bleWriter.close()
        btClassicWriter.close()
        cellWriter.close()
    }
}
