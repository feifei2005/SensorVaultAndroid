package com.sensorvault.collector.collectors

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.rtt.RangingRequest
import android.net.wifi.rtt.RangingResult
import android.net.wifi.rtt.RangingResultCallback
import android.net.wifi.rtt.WifiRttManager
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.PowerManager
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
import com.sensorvault.collector.storage.DbRecord
import com.sensorvault.collector.storage.SensorDatabase
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class WirelessCollector(
    private val context: Context,
    private val config: CollectorConfig,
    private val database: SensorDatabase
) {
    companion object {
        private const val TAG = "WirelessCollector"
        private const val BLE_WATCHDOG_INTERVAL_MS = 30_000L
        private const val BLE_WATCHDOG_TIMEOUT_MS = 90_000L
        private const val BLE_RETRY_DELAY_MS = 30_000L
        private const val BLE_PERIODIC_RESTART_MS = 10 * 60_000L
    }

    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val wifiRttManager: WifiRttManager? =
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)) {
            context.getSystemService(Context.WIFI_RTT_RANGING_SERVICE) as? WifiRttManager
        } else null
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    private val subscriptionManager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private val cellExecutor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    @Volatile
    private var bleScanning = false
    @Volatile
    private var lastBleResultMs = 0L
    @Volatile
    private var lastBleRestartMs = 0L
    @Volatile
    private var screenOn = true
    private var activeNetworkScan: NetworkScan? = null
    private val observedBleMfrIds = ConcurrentHashMap.newKeySet<Int>()
    private val observedBleServiceUuids = ConcurrentHashMap.newKeySet<String>()

    private val bleWatchdogRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val now = System.currentTimeMillis()
            val silentMs = now - lastBleResultMs
            val periodicRestart = now - lastBleRestartMs > BLE_PERIODIC_RESTART_MS
            if (!bleScanning || silentMs > BLE_WATCHDOG_TIMEOUT_MS || periodicRestart) {
                Log.w(
                    TAG,
                    "BLE scan watchdog restart (scanning=$bleScanning, silent=${silentMs}ms, " +
                        "periodic=$periodicRestart, screenOn=$screenOn)"
                )
                restartBleScan()
            }
            handler?.postDelayed(this, BLE_WATCHDOG_INTERVAL_MS)
        }
    }

    private val radioStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    Log.i(TAG, "Screen ON → restart BLE scan in LOW_LATENCY mode")
                    restartBleScan()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    Log.i(TAG, "Screen OFF → restart BLE scan in LOW_POWER mode")
                    restartBleScan()
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                        BluetoothAdapter.STATE_ON -> {
                            Log.i(TAG, "Bluetooth ON → restart BLE scan")
                            bleScanning = false
                            restartBleScan()
                        }
                        BluetoothAdapter.STATE_OFF -> {
                            Log.i(TAG, "Bluetooth OFF → BLE scan stopped")
                            bleScanning = false
                        }
                    }
                }
            }
        }
    }

    private val wifiReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) return
            if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) return
            val wallMs = System.currentTimeMillis()
            val results = runCatching { wifiManager.scanResults }.getOrDefault(emptyList())
            results.forEach { r ->
                database.enqueue(
                    DbRecord.Wifi(
                        wallTimeMs = wallMs,
                        bssid = r.BSSID ?: "",
                        ssid = r.SSID ?: "",
                        rssiDbm = r.level,
                        freqMhz = r.frequency,
                        centerFreq0Mhz = r.centerFreq0,
                        centerFreq1Mhz = r.centerFreq1,
                        channelWidth = r.channelWidth,
                        wifiStandard = r.wifiStandard,
                        capabilities = r.capabilities ?: "",
                        timestampUs = r.timestamp
                    )
                )
            }
            // Zero-overhead Wi-Fi RTT: only trigger ranging when 802.11mc FTM APs are actually seen
            val rttAps = results.filter { it.is80211mcResponder }
            if (rttAps.isNotEmpty()) {
                triggerWifiRttRanging(rttAps)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerWifiRttRanging(responders: List<android.net.wifi.ScanResult>) {
        val mgr = wifiRttManager ?: return
        if (!mgr.isAvailable || !hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) return
        val maxPeers = RangingRequest.getMaxPeers()
        val req = RangingRequest.Builder()
            .addAccessPoints(responders.take(maxPeers))
            .build()
        runCatching {
            mgr.startRanging(req, cellExecutor, object : RangingResultCallback() {
                override fun onRangingFailure(code: Int) {
                    Log.w(TAG, "Wi-Fi RTT ranging failure code=$code")
                }

                override fun onRangingResults(results: MutableList<RangingResult>) {
                    val now = System.currentTimeMillis()
                    for (r in results) {
                        val mac = r.macAddress?.toString() ?: ""
                        val ok = r.status == RangingResult.STATUS_SUCCESS
                        database.enqueue(
                            DbRecord.WifiRtt(
                                wallTimeMs = now,
                                mac = mac,
                                status = r.status,
                                distanceMm = if (ok) r.distanceMm else -1,
                                distanceStdMm = if (ok) r.distanceStdDevMm else -1,
                                rssiDbm = if (ok) r.rssi else -999,
                                numAttempted = if (ok) r.numAttemptedMeasurements else 0,
                                numSuccessful = if (ok) r.numSuccessfulMeasurements else 0
                            )
                        )
                    }
                }
            })
        }.onFailure {
            Log.w(TAG, "Wi-Fi RTT startRanging error: ${it.message}")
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
            database.enqueue(
                DbRecord.BtClassic(
                    wallTimeMs = System.currentTimeMillis(),
                    mac = dev.address ?: "",
                    name = name,
                    rssiDbm = rssi,
                    deviceType = devType
                )
            )
        }
    }

    private val bleCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            lastBleResultMs = System.currentTimeMillis()
            val wallMs = System.currentTimeMillis()
            val dev = result.device
            val name = if (hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) {
                runCatching { dev.name ?: "" }.getOrDefault("")
            } else ""
            val mfrSparse = result.scanRecord?.manufacturerSpecificData
            if (mfrSparse != null) {
                for (i in 0 until mfrSparse.size()) {
                    observedBleMfrIds.add(mfrSparse.keyAt(i))
                }
            }
            result.scanRecord?.serviceUuids?.forEach { observedBleServiceUuids.add(it.toString()) }
            val mfrIds = buildString {
                if (mfrSparse != null) {
                    for (i in 0 until mfrSparse.size()) {
                        if (i > 0) append(';')
                        append("0x").append(mfrSparse.keyAt(i).toString(16))
                    }
                }
            }
            database.enqueue(
                DbRecord.Ble(
                    wallTimeMs = wallMs,
                    mac = dev.address ?: "",
                    name = name,
                    rssiDbm = result.rssi,
                    txPower = result.txPower,
                    primaryPhy = result.primaryPhy,
                    connectable = if (result.isConnectable) 1 else 0,
                    mfrIds = mfrIds
                )
            )
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "BLE scan failed: code=$errorCode; retrying in ${BLE_RETRY_DELAY_MS}ms")
            bleScanning = false
            handler?.postDelayed({
                if (running.get()) {
                    bleScanning = false
                    startBleContinuous()
                }
            }, BLE_RETRY_DELAY_MS)
        }
    }

    // Independent per-modality schedulers (cell=1s, wifi=15s, btClassic=60s, BLE=continuous)
    private val cellInfoRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            triggerMultiSimCellUpdate()
            handler?.postDelayed(this, config.cellInfoIntervalMs)
        }
    }

    private val wifiScanRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            triggerWifiScan()
            handler?.postDelayed(this, config.wifiScanIntervalMs)
        }
    }

    private val btClassicRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            triggerBtClassicSweep()
            handler?.postDelayed(this, config.btClassicSweepIntervalMs)
        }
    }

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ht = HandlerThread("WirelessCollectorThread").apply { start() }
        handlerThread = ht
        handler = Handler(ht.looper)
        screenOn = powerManager.isInteractive
        lastBleRestartMs = System.currentTimeMillis()

        runCatching {
            context.registerReceiver(
                radioStateReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                }
            )
        }
        runCatching {
            context.registerReceiver(wifiReceiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
        }
        if (config.enableFullBandRfSweep) {
            runCatching {
                context.registerReceiver(btClassicReceiver, IntentFilter(BluetoothDevice.ACTION_FOUND))
            }
            startFullBandModemNetworkScan()
            handler?.post(btClassicRunnable)
        }
        handler?.post(cellInfoRunnable)
        handler?.post(wifiScanRunnable)
        startBleContinuous()
        handler?.postDelayed(bleWatchdogRunnable, BLE_WATCHDOG_INTERVAL_MS)
    }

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
                60,
                true,
                5,
                null
            )
            activeNetworkScan = telephonyManager.requestNetworkScan(
                request,
                cellExecutor,
                object : TelephonyScanManager.NetworkScanCallback() {
                    override fun onResults(results: MutableList<CellInfo>) {
                        enqueueCellList("NETSCAN", -1, results)
                    }

                    override fun onError(error: Int) {
                        Log.w(TAG, "Full-band NetworkScan error=$error; 1s neighbor cell polling stays active")
                    }

                    override fun onComplete() = Unit
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Full-band NetworkScan unavailable (${t.message}); using multi-SIM polling")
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
                    enqueueCellList("POLL", subId, cellInfo)
                }
            })
        }.onFailure {
            val cached = runCatching { tm.allCellInfo }.getOrDefault(emptyList())
            if (cached != null) enqueueCellList("CACHED", subId, cached)
        }
    }

    private fun enqueueCellList(source: String, subId: Int, list: List<CellInfo>) {
        val wallMs = System.currentTimeMillis()
        for (info in list) {
            val rec = when (info) {
                is CellInfoLte -> {
                    val id = info.cellIdentity
                    val sig = info.cellSignalStrength
                    DbRecord.CellRf(
                        wallTimeMs = wallMs, source = source, subId = subId, rat = "LTE",
                        registered = if (info.isRegistered) 1 else 0,
                        mcc = id.mccString ?: "", mnc = id.mncString ?: "",
                        tacOrLac = id.tac.toLong(), cidOrNci = id.ci.toLong(),
                        pciOrPsc = id.pci, channelArfcn = id.earfcn,
                        bwOrBands = id.bandwidth.toString(),
                        rsrpOrDbm = cleanSignal(sig.rsrp), rsrq = cleanSignal(sig.rsrq),
                        sinr = cleanSignal(sig.rssnr), level = cleanSignal(sig.level)
                    )
                }
                is CellInfoNr -> {
                    val id = info.cellIdentity as? CellIdentityNr
                    val sig = info.cellSignalStrength as? CellSignalStrengthNr
                    val rsrp = cleanSignal(sig?.ssRsrp ?: CellInfo.UNAVAILABLE).takeIf { it != -1 }
                        ?: cleanSignal(sig?.csiRsrp ?: CellInfo.UNAVAILABLE).takeIf { it != -1 }
                        ?: cleanSignal(info.cellSignalStrength.dbm)
                    val rsrq = cleanSignal(sig?.ssRsrq ?: sig?.csiRsrq ?: CellInfo.UNAVAILABLE)
                    val sinr = cleanSignal(sig?.ssSinr ?: sig?.csiSinr ?: CellInfo.UNAVAILABLE)
                    DbRecord.CellRf(
                        wallTimeMs = wallMs, source = source, subId = subId, rat = "NR",
                        registered = if (info.isRegistered) 1 else 0,
                        mcc = id?.mccString ?: "", mnc = id?.mncString ?: "",
                        tacOrLac = (id?.tac ?: -1).toLong(), cidOrNci = id?.nci ?: -1L,
                        pciOrPsc = id?.pci ?: -1, channelArfcn = id?.nrarfcn ?: -1,
                        bwOrBands = id?.bands?.joinToString(";") ?: "",
                        rsrpOrDbm = rsrp, rsrq = rsrq, sinr = sinr, level = cleanSignal(info.cellSignalStrength.level)
                    )
                }
                is CellInfoWcdma -> {
                    val id = info.cellIdentity
                    val sig = info.cellSignalStrength
                    DbRecord.CellRf(
                        wallTimeMs = wallMs, source = source, subId = subId, rat = "WCDMA",
                        registered = if (info.isRegistered) 1 else 0,
                        mcc = id.mccString ?: "", mnc = id.mncString ?: "",
                        tacOrLac = id.lac.toLong(), cidOrNci = id.cid.toLong(),
                        pciOrPsc = id.psc, channelArfcn = id.uarfcn, bwOrBands = "",
                        rsrpOrDbm = cleanSignal(sig.dbm), rsrq = -1, sinr = -1, level = cleanSignal(sig.level)
                    )
                }
                is CellInfoGsm -> {
                    val id = info.cellIdentity
                    val sig = info.cellSignalStrength
                    DbRecord.CellRf(
                        wallTimeMs = wallMs, source = source, subId = subId, rat = "GSM",
                        registered = if (info.isRegistered) 1 else 0,
                        mcc = id.mccString ?: "", mnc = id.mncString ?: "",
                        tacOrLac = id.lac.toLong(), cidOrNci = id.cid.toLong(),
                        pciOrPsc = -1, channelArfcn = id.arfcn, bwOrBands = "",
                        rsrpOrDbm = cleanSignal(sig.dbm), rsrq = -1, sinr = -1, level = cleanSignal(sig.level)
                    )
                }
                else -> continue
            }
            database.enqueue(rec)
        }
    }

    private fun cleanSignal(value: Int): Int =
        if (value == CellInfo.UNAVAILABLE) -1 else value

    /**
     * Android 8.1+ suspends *unfiltered* BLE scans while the screen is off
     * (ScanManager.requiresScreenOn()). A non-empty filter list makes the scan
     * "filtered" and allows LOW_LATENCY scans to continue. Android 12/MIUI does
     * not treat an empty ScanFilter as a valid filter, so use real manufacturer
     * IDs/service UUIDs. Start with common IDs and add IDs observed during the
     * screen-on phase; this covers the vast majority of cabin devices.
     */
    private fun buildBleFilters(): List<ScanFilter> {
        val filters = mutableListOf<ScanFilter>()
        val baseMfrIds = listOf(
            0x004C, // Apple
            0x0006, // Microsoft
            0x0075, // Samsung
            0x00E0, // Google
            0x038F, 0x09C6, 0x027D, 0x079A, 0x012D, 0x05D6, 0xFFFF
        )
        (baseMfrIds + observedBleMfrIds.toList()).distinct().take(64).forEach { id ->
            runCatching {
                filters.add(
                    ScanFilter.Builder()
                        .setManufacturerData(id, ByteArray(0), ByteArray(0))
                        .build()
                )
            }
        }
        val baseServiceUuids = listOf(
            "0000180f-0000-1000-8000-00805f9b34fb",
            "0000180a-0000-1000-8000-00805f9b34fb",
            "0000180d-0000-1000-8000-00805f9b34fb",
            "00001812-0000-1000-8000-00805f9b34fb",
            "0000181a-0000-1000-8000-00805f9b34fb",
            "0000181c-0000-1000-8000-00805f9b34fb",
            "00001826-0000-1000-8000-00805f9b34fb",
            "00001827-0000-1000-8000-00805f9b34fb",
            "0000fe95-0000-1000-8000-00805f9b34fb",
            "0000feaa-0000-1000-8000-00805f9b34fb",
            "0000fff0-0000-1000-8000-00805f9b34fb",
            "0000fff1-0000-1000-8000-00805f9b34fb",
            "0000fd6f-0000-1000-8000-00805f9b34fb"
        ) + observedBleServiceUuids.toList()
        baseServiceUuids.distinct().take(32).forEach { uuid ->
            runCatching {
                filters.add(ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(uuid)).build())
            }
        }
        return filters
    }

    @SuppressLint("MissingPermission")
    private fun startBleContinuous() {
        if (!hasPerm(Manifest.permission.BLUETOOTH_SCAN)) return
        val adapter = btManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "BLE start skipped: adapter unavailable/disabled (screenOn=$screenOn)")
            return
        }
        val scanner: BluetoothLeScanner = adapter.bluetoothLeScanner ?: return
        if (bleScanning) return

        // LOW_LATENCY is only appropriate while the screen is on. For long background sessions,
        // Android 8+/OEM power management suspends unfiltered LOW_LATENCY scans when the screen
        // turns off; switch to LOW_POWER (and let the watchdog restart it) to keep coverage.
        val useLowLatency = config.bleContinuousLowLatency && screenOn
        val mode = if (useLowLatency) {
            ScanSettings.SCAN_MODE_LOW_LATENCY
        } else {
            ScanSettings.SCAN_MODE_LOW_POWER
        }
        val settings = ScanSettings.Builder()
            .setScanMode(mode)
            .build()
        // Unfiltered scans are suspended by Android when the screen is off. Use a
        // non-empty filter list in that case so a foreground-service LOW_LATENCY scan
        // can continue; keep the unfiltered scan when screen is on for maximum coverage.
        val filters: List<ScanFilter>? = if (screenOn) null else buildBleFilters()
        runCatching {
            scanner.startScan(filters, settings, bleCallback)
            bleScanning = true
            lastBleResultMs = System.currentTimeMillis()
            lastBleRestartMs = System.currentTimeMillis()
            Log.i(
                TAG,
                "BLE scan started mode=${if (useLowLatency) "LOW_LATENCY" else "LOW_POWER"}, " +
                    "screenOn=$screenOn, filters=${filters?.size ?: 0}"
            )
        }.onFailure {
            Log.w(TAG, "BLE startScan error: ${it.message}")
            bleScanning = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun restartBleScan() {
        val scanner = btManager.adapter?.bluetoothLeScanner
        runCatching { scanner?.stopScan(bleCallback) }
        bleScanning = false
        val now = System.currentTimeMillis()
        lastBleResultMs = now
        lastBleRestartMs = now
        startBleContinuous()
    }

    @SuppressLint("MissingPermission")
    private fun triggerBtClassicSweep() {
        if (!hasPerm(Manifest.permission.BLUETOOTH_SCAN)) return
        val adapter = btManager.adapter ?: return
        if (!adapter.isEnabled || adapter.isDiscovering) return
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
        runCatching { context.unregisterReceiver(radioStateReceiver) }
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        handler = null
        cellExecutor.shutdownNow()
    }
}
