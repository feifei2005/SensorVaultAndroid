package com.sensorvault.collector.storage

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import android.util.Log
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class DbRecord {
    data class Imu(
        val sensorType: String,
        val timestampNs: Long,
        val wallTimeMs: Long,
        val x: Float,
        val y: Float,
        val z: Float,
        val biasX: Float,
        val biasY: Float,
        val biasZ: Float,
        val isUncalibrated: Int,
        val accuracy: Int
    ) : DbRecord()

    data class Loc(
        val wallTimeMs: Long,
        val elapsedNs: Long,
        val provider: String,
        val lat: Double,
        val lon: Double,
        val alt: Double,
        val accuracyM: Float,
        val speedMps: Float,
        val bearingDeg: Float
    ) : DbRecord()

    data class GnssRf(
        val wallTimeMs: Long,
        val constellation: String,
        val svid: Int,
        val carrierFreqHz: Float,
        val cn0DbHz: Float,
        val basebandCn0DbHz: Float,
        val elevationDeg: Float,
        val azimuthDeg: Float,
        val usedInFix: Int
    ) : DbRecord()

    data class GnssMeas(
        val wallTimeMs: Long,
        val clockTimeNs: Long,
        val clockFullBiasNs: Long,
        val clockBiasNs: Double,
        val clockDriftNsps: Double,
        val constellation: String,
        val svid: Int,
        val timeOffsetNs: Double,
        val state: Int,
        val receivedSvTimeNs: Long,
        val receivedSvTimeUncNs: Long,
        val cn0DbHz: Double,
        val basebandCn0DbHz: Double,
        val pseudorangeRateMps: Double,
        val pseudorangeRateUncMps: Double,
        val adrState: Int,
        val adrM: Double,
        val adrUncM: Double,
        val carrierFreqHz: Float,
        val multipathIndicator: Int
    ) : DbRecord()

    data class GnssNav(
        val wallTimeMs: Long,
        val type: Int,
        val svid: Int,
        val messageId: Int,
        val submessageId: Int,
        val status: Int,
        val dataHex: String
    ) : DbRecord()

    data class Wifi(
        val wallTimeMs: Long,
        val bssid: String,
        val ssid: String,
        val rssiDbm: Int,
        val freqMhz: Int,
        val centerFreq0Mhz: Int,
        val centerFreq1Mhz: Int,
        val channelWidth: Int,
        val wifiStandard: Int,
        val capabilities: String,
        val timestampUs: Long
    ) : DbRecord()

    data class WifiRtt(
        val wallTimeMs: Long,
        val mac: String,
        val status: Int,
        val distanceMm: Int,
        val distanceStdMm: Int,
        val rssiDbm: Int,
        val numAttempted: Int,
        val numSuccessful: Int
    ) : DbRecord()

    data class Ble(
        val wallTimeMs: Long,
        val mac: String,
        val name: String,
        val rssiDbm: Int,
        val txPower: Int,
        val primaryPhy: Int,
        val connectable: Int,
        val mfrIds: String
    ) : DbRecord()

    data class BtClassic(
        val wallTimeMs: Long,
        val mac: String,
        val name: String,
        val rssiDbm: Int,
        val deviceType: Int
    ) : DbRecord()

    data class CellRf(
        val wallTimeMs: Long,
        val source: String,
        val subId: Int,
        val rat: String,
        val registered: Int,
        val mcc: String,
        val mnc: String,
        val tacOrLac: Long,
        val cidOrNci: Long,
        val pciOrPsc: Int,
        val channelArfcn: Int,
        val bwOrBands: String,
        val rsrpOrDbm: Int,
        val rsrq: Int,
        val sinr: Int,
        val level: Int
    ) : DbRecord()

    data class AudioSeg(
        val startMs: Long,
        val endMs: Long,
        val fileName: String,
        val format: String,
        val channels: Int,
        val sampleRate: Int,
        val encoderName: String,
        val hwAccelerated: Int,
        val bytes: Long
    ) : DbRecord()
}

class SensorDatabase(
    sessionDir: File,
    private val totalBytesCounter: AtomicLong
) {
    companion object {
        private const val TAG = "SensorDatabase"
        private const val QUEUE_CAPACITY = 32768
        private const val BATCH_MAX = 256
    }

    val dbFile: File = File(sessionDir, "sensor_data.db")
    private val db: SQLiteDatabase
    private val queue = ArrayBlockingQueue<DbRecord>(QUEUE_CAPACITY)
    private val running = AtomicBoolean(true)
    val droppedCount = AtomicLong(0L)

    private val stmtImu: SQLiteStatement
    private val stmtLoc: SQLiteStatement
    private val stmtGnss: SQLiteStatement
    private val stmtGnssMeas: SQLiteStatement
    private val stmtGnssNav: SQLiteStatement
    private val stmtWifi: SQLiteStatement
    private val stmtWifiRtt: SQLiteStatement
    private val stmtBle: SQLiteStatement
    private val stmtBtClassic: SQLiteStatement
    private val stmtCell: SQLiteStatement
    private val stmtAudio: SQLiteStatement

    private val writerThread: Thread

    init {
        db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        db.enableWriteAheadLogging()
        db.execSQL("PRAGMA synchronous = NORMAL;")
        db.execSQL("PRAGMA temp_store = MEMORY;")
        createSchema(db)

        stmtImu = db.compileStatement(
            "INSERT INTO imu_samples(sensor_type,timestamp_ns,wall_time_ms,x,y,z,bias_x,bias_y,bias_z,is_uncalibrated,accuracy) VALUES(?,?,?,?,?,?,?,?,?,?,?)"
        )
        stmtLoc = db.compileStatement(
            "INSERT INTO locations(wall_time_ms,elapsed_ns,provider,lat,lon,alt,accuracy_m,speed_mps,bearing_deg) VALUES(?,?,?,?,?,?,?,?,?)"
        )
        stmtGnss = db.compileStatement(
            "INSERT INTO gnss_rf(wall_time_ms,constellation,svid,carrier_freq_hz,cn0_dbhz,baseband_cn0_dbhz,elevation_deg,azimuth_deg,used_in_fix) VALUES(?,?,?,?,?,?,?,?,?)"
        )
        stmtGnssMeas = db.compileStatement(
            "INSERT INTO gnss_measurements(wall_time_ms,clock_time_ns,clock_full_bias_ns,clock_bias_ns,clock_drift_nsps,constellation,svid,time_offset_ns,state,received_sv_time_ns,received_sv_time_unc_ns,cn0_dbhz,baseband_cn0_dbhz,pseudorange_rate_mps,pseudorange_rate_unc_mps,adr_state,adr_m,adr_unc_m,carrier_freq_hz,multipath_indicator) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
        )
        stmtGnssNav = db.compileStatement(
            "INSERT INTO gnss_nav_messages(wall_time_ms,type,svid,message_id,submessage_id,status,data_hex) VALUES(?,?,?,?,?,?,?)"
        )
        stmtWifi = db.compileStatement(
            "INSERT INTO wifi_scans(wall_time_ms,bssid,ssid,rssi_dbm,freq_mhz,center_freq0_mhz,center_freq1_mhz,channel_width,wifi_standard,capabilities,timestamp_us) VALUES(?,?,?,?,?,?,?,?,?,?,?)"
        )
        stmtWifiRtt = db.compileStatement(
            "INSERT INTO wifi_rtt(wall_time_ms,mac,status,distance_mm,distance_std_mm,rssi_dbm,num_attempted,num_successful) VALUES(?,?,?,?,?,?,?,?)"
        )
        stmtBle = db.compileStatement(
            "INSERT INTO ble_scans(wall_time_ms,mac,name,rssi_dbm,tx_power,primary_phy,connectable,mfr_ids) VALUES(?,?,?,?,?,?,?,?)"
        )
        stmtBtClassic = db.compileStatement(
            "INSERT INTO bt_classic(wall_time_ms,mac,name,rssi_dbm,device_type) VALUES(?,?,?,?,?)"
        )
        stmtCell = db.compileStatement(
            "INSERT INTO cellular_rf(wall_time_ms,source,sub_id,rat,registered,mcc,mnc,tac_or_lac,cid_or_nci,pci_or_psc,channel_arfcn,bw_or_bands,rsrp_or_dbm,rsrq,sinr,level) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
        )
        stmtAudio = db.compileStatement(
            "INSERT INTO audio_segments(start_ms,end_ms,file_name,format,channels,sample_rate,encoder_name,hw_accelerated,bytes) VALUES(?,?,?,?,?,?,?,?,?)"
        )

        writerThread = Thread({ runWriterLoop() }, "SensorDbWriter").apply { start() }
    }

    private fun createSchema(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS imu_samples (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sensor_type TEXT NOT NULL,
                timestamp_ns INTEGER NOT NULL,
                wall_time_ms INTEGER NOT NULL,
                x REAL NOT NULL,
                y REAL NOT NULL,
                z REAL NOT NULL,
                bias_x REAL NOT NULL,
                bias_y REAL NOT NULL,
                bias_z REAL NOT NULL,
                is_uncalibrated INTEGER NOT NULL,
                accuracy INTEGER NOT NULL
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_imu_time ON imu_samples(sensor_type, wall_time_ms)")

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS locations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                wall_time_ms INTEGER NOT NULL,
                elapsed_ns INTEGER NOT NULL,
                provider TEXT NOT NULL,
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                alt REAL NOT NULL,
                accuracy_m REAL NOT NULL,
                speed_mps REAL NOT NULL,
                bearing_deg REAL NOT NULL
            )
        """)

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS gnss_rf (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                wall_time_ms INTEGER NOT NULL,
                constellation TEXT NOT NULL,
                svid INTEGER NOT NULL,
                carrier_freq_hz REAL NOT NULL,
                cn0_dbhz REAL NOT NULL,
                baseband_cn0_dbhz REAL NOT NULL,
                elevation_deg REAL NOT NULL,
                azimuth_deg REAL NOT NULL,
                used_in_fix INTEGER NOT NULL
            )
        """)

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS gnss_measurements (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                wall_time_ms INTEGER NOT NULL,
                clock_time_ns INTEGER NOT NULL,
                clock_full_bias_ns INTEGER NOT NULL,
                clock_bias_ns REAL NOT NULL,
                clock_drift_nsps REAL NOT NULL,
                constellation TEXT NOT NULL,
                svid INTEGER NOT NULL,
                time_offset_ns REAL NOT NULL,
                state INTEGER NOT NULL,
                received_sv_time_ns INTEGER NOT NULL,
                received_sv_time_unc_ns INTEGER NOT NULL,
                cn0_dbhz REAL NOT NULL,
                baseband_cn0_dbhz REAL NOT NULL,
                pseudorange_rate_mps REAL NOT NULL,
                pseudorange_rate_unc_mps REAL NOT NULL,
                adr_state INTEGER NOT NULL,
                adr_m REAL NOT NULL,
                adr_unc_m REAL NOT NULL,
                carrier_freq_hz REAL NOT NULL,
                multipath_indicator INTEGER NOT NULL
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_gnss_meas_time ON gnss_measurements(wall_time_ms)")

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS gnss_nav_messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                wall_time_ms INTEGER NOT NULL,
                type INTEGER NOT NULL,
                svid INTEGER NOT NULL,
                message_id INTEGER NOT NULL,
                submessage_id INTEGER NOT NULL,
                status INTEGER NOT NULL,
                data_hex TEXT NOT NULL
            )
        """)

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS wifi_scans (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                wall_time_ms INTEGER NOT NULL,
                bssid TEXT NOT NULL,
                ssid TEXT NOT NULL,
                rssi_dbm INTEGER NOT NULL,
                freq_mhz INTEGER NOT NULL,
                center_freq0_mhz INTEGER NOT NULL,
                center_freq1_mhz INTEGER NOT NULL,
                channel_width INTEGER NOT NULL,
                wifi_standard INTEGER NOT NULL,
                capabilities TEXT NOT NULL,
                timestamp_us INTEGER NOT NULL
            )
        """)

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS wifi_rtt (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                wall_time_ms INTEGER NOT NULL,
                mac TEXT NOT NULL,
                status INTEGER NOT NULL,
                distance_mm INTEGER NOT NULL,
                distance_std_mm INTEGER NOT NULL,
                rssi_dbm INTEGER NOT NULL,
                num_attempted INTEGER NOT NULL,
                num_successful INTEGER NOT NULL
            )
        """)

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS ble_scans (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                wall_time_ms INTEGER NOT NULL,
                mac TEXT NOT NULL,
                name TEXT NOT NULL,
                rssi_dbm INTEGER NOT NULL,
                tx_power INTEGER NOT NULL,
                primary_phy INTEGER NOT NULL,
                connectable INTEGER NOT NULL,
                mfr_ids TEXT NOT NULL
            )
        """)

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS bt_classic (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                wall_time_ms INTEGER NOT NULL,
                mac TEXT NOT NULL,
                name TEXT NOT NULL,
                rssi_dbm INTEGER NOT NULL,
                device_type INTEGER NOT NULL
            )
        """)

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS cellular_rf (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                wall_time_ms INTEGER NOT NULL,
                source TEXT NOT NULL,
                sub_id INTEGER NOT NULL,
                rat TEXT NOT NULL,
                registered INTEGER NOT NULL,
                mcc TEXT NOT NULL,
                mnc TEXT NOT NULL,
                tac_or_lac INTEGER NOT NULL,
                cid_or_nci INTEGER NOT NULL,
                pci_or_psc INTEGER NOT NULL,
                channel_arfcn INTEGER NOT NULL,
                bw_or_bands TEXT NOT NULL,
                rsrp_or_dbm INTEGER NOT NULL,
                rsrq INTEGER NOT NULL,
                sinr INTEGER NOT NULL,
                level INTEGER NOT NULL
            )
        """)

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS audio_segments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                start_ms INTEGER NOT NULL,
                end_ms INTEGER NOT NULL,
                file_name TEXT NOT NULL,
                format TEXT NOT NULL,
                channels INTEGER NOT NULL,
                sample_rate INTEGER NOT NULL,
                encoder_name TEXT NOT NULL,
                hw_accelerated INTEGER NOT NULL,
                bytes INTEGER NOT NULL
            )
        """)
    }

    fun enqueue(record: DbRecord) {
        if (!running.get()) return
        if (!queue.offer(record)) {
            droppedCount.incrementAndGet()
        }
    }

    private fun runWriterLoop() {
        val batch = ArrayList<DbRecord>(BATCH_MAX)
        var lastKnownDbBytes = 0L

        while (running.get() || queue.isNotEmpty()) {
            val first = try {
                queue.poll(1000L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                if (!running.get()) null else continue
            } ?: continue

            batch.clear()
            batch.add(first)
            queue.drainTo(batch, BATCH_MAX - 1)

            try {
                db.beginTransactionNonExclusive()
                for (rec in batch) {
                    insertRecord(rec)
                }
                db.setTransactionSuccessful()
            } catch (t: Throwable) {
                Log.e(TAG, "SQLite batch insert error: ${t.message}")
            } finally {
                runCatching { db.endTransaction() }
            }

            val walFile = File(dbFile.absolutePath + "-wal")
            val curBytes = dbFile.length() + (if (walFile.exists()) walFile.length() else 0L)
            if (curBytes > lastKnownDbBytes) {
                totalBytesCounter.addAndGet(curBytes - lastKnownDbBytes)
                lastKnownDbBytes = curBytes
            }
        }
    }

    private fun insertRecord(rec: DbRecord) {
        when (rec) {
            is DbRecord.Imu -> {
                stmtImu.clearBindings()
                stmtImu.bindString(1, rec.sensorType)
                stmtImu.bindLong(2, rec.timestampNs)
                stmtImu.bindLong(3, rec.wallTimeMs)
                stmtImu.bindDouble(4, rec.x.toDouble())
                stmtImu.bindDouble(5, rec.y.toDouble())
                stmtImu.bindDouble(6, rec.z.toDouble())
                stmtImu.bindDouble(7, rec.biasX.toDouble())
                stmtImu.bindDouble(8, rec.biasY.toDouble())
                stmtImu.bindDouble(9, rec.biasZ.toDouble())
                stmtImu.bindLong(10, rec.isUncalibrated.toLong())
                stmtImu.bindLong(11, rec.accuracy.toLong())
                stmtImu.executeInsert()
            }
            is DbRecord.Loc -> {
                stmtLoc.clearBindings()
                stmtLoc.bindLong(1, rec.wallTimeMs)
                stmtLoc.bindLong(2, rec.elapsedNs)
                stmtLoc.bindString(3, rec.provider)
                stmtLoc.bindDouble(4, rec.lat)
                stmtLoc.bindDouble(5, rec.lon)
                stmtLoc.bindDouble(6, rec.alt)
                stmtLoc.bindDouble(7, rec.accuracyM.toDouble())
                stmtLoc.bindDouble(8, rec.speedMps.toDouble())
                stmtLoc.bindDouble(9, rec.bearingDeg.toDouble())
                stmtLoc.executeInsert()
            }
            is DbRecord.GnssRf -> {
                stmtGnss.clearBindings()
                stmtGnss.bindLong(1, rec.wallTimeMs)
                stmtGnss.bindString(2, rec.constellation)
                stmtGnss.bindLong(3, rec.svid.toLong())
                stmtGnss.bindDouble(4, rec.carrierFreqHz.toDouble())
                stmtGnss.bindDouble(5, rec.cn0DbHz.toDouble())
                stmtGnss.bindDouble(6, rec.basebandCn0DbHz.toDouble())
                stmtGnss.bindDouble(7, rec.elevationDeg.toDouble())
                stmtGnss.bindDouble(8, rec.azimuthDeg.toDouble())
                stmtGnss.bindLong(9, rec.usedInFix.toLong())
                stmtGnss.executeInsert()
            }
            is DbRecord.GnssMeas -> {
                stmtGnssMeas.clearBindings()
                stmtGnssMeas.bindLong(1, rec.wallTimeMs)
                stmtGnssMeas.bindLong(2, rec.clockTimeNs)
                stmtGnssMeas.bindLong(3, rec.clockFullBiasNs)
                stmtGnssMeas.bindDouble(4, rec.clockBiasNs)
                stmtGnssMeas.bindDouble(5, rec.clockDriftNsps)
                stmtGnssMeas.bindString(6, rec.constellation)
                stmtGnssMeas.bindLong(7, rec.svid.toLong())
                stmtGnssMeas.bindDouble(8, rec.timeOffsetNs)
                stmtGnssMeas.bindLong(9, rec.state.toLong())
                stmtGnssMeas.bindLong(10, rec.receivedSvTimeNs)
                stmtGnssMeas.bindLong(11, rec.receivedSvTimeUncNs)
                stmtGnssMeas.bindDouble(12, rec.cn0DbHz)
                stmtGnssMeas.bindDouble(13, rec.basebandCn0DbHz)
                stmtGnssMeas.bindDouble(14, rec.pseudorangeRateMps)
                stmtGnssMeas.bindDouble(15, rec.pseudorangeRateUncMps)
                stmtGnssMeas.bindLong(16, rec.adrState.toLong())
                stmtGnssMeas.bindDouble(17, rec.adrM)
                stmtGnssMeas.bindDouble(18, rec.adrUncM)
                stmtGnssMeas.bindDouble(19, rec.carrierFreqHz.toDouble())
                stmtGnssMeas.bindLong(20, rec.multipathIndicator.toLong())
                stmtGnssMeas.executeInsert()
            }
            is DbRecord.GnssNav -> {
                stmtGnssNav.clearBindings()
                stmtGnssNav.bindLong(1, rec.wallTimeMs)
                stmtGnssNav.bindLong(2, rec.type.toLong())
                stmtGnssNav.bindLong(3, rec.svid.toLong())
                stmtGnssNav.bindLong(4, rec.messageId.toLong())
                stmtGnssNav.bindLong(5, rec.submessageId.toLong())
                stmtGnssNav.bindLong(6, rec.status.toLong())
                stmtGnssNav.bindString(7, rec.dataHex)
                stmtGnssNav.executeInsert()
            }
            is DbRecord.Wifi -> {
                stmtWifi.clearBindings()
                stmtWifi.bindLong(1, rec.wallTimeMs)
                stmtWifi.bindString(2, rec.bssid)
                stmtWifi.bindString(3, rec.ssid)
                stmtWifi.bindLong(4, rec.rssiDbm.toLong())
                stmtWifi.bindLong(5, rec.freqMhz.toLong())
                stmtWifi.bindLong(6, rec.centerFreq0Mhz.toLong())
                stmtWifi.bindLong(7, rec.centerFreq1Mhz.toLong())
                stmtWifi.bindLong(8, rec.channelWidth.toLong())
                stmtWifi.bindLong(9, rec.wifiStandard.toLong())
                stmtWifi.bindString(10, rec.capabilities)
                stmtWifi.bindLong(11, rec.timestampUs)
                stmtWifi.executeInsert()
            }
            is DbRecord.WifiRtt -> {
                stmtWifiRtt.clearBindings()
                stmtWifiRtt.bindLong(1, rec.wallTimeMs)
                stmtWifiRtt.bindString(2, rec.mac)
                stmtWifiRtt.bindLong(3, rec.status.toLong())
                stmtWifiRtt.bindLong(4, rec.distanceMm.toLong())
                stmtWifiRtt.bindLong(5, rec.distanceStdMm.toLong())
                stmtWifiRtt.bindLong(6, rec.rssiDbm.toLong())
                stmtWifiRtt.bindLong(7, rec.numAttempted.toLong())
                stmtWifiRtt.bindLong(8, rec.numSuccessful.toLong())
                stmtWifiRtt.executeInsert()
            }
            is DbRecord.Ble -> {
                stmtBle.clearBindings()
                stmtBle.bindLong(1, rec.wallTimeMs)
                stmtBle.bindString(2, rec.mac)
                stmtBle.bindString(3, rec.name)
                stmtBle.bindLong(4, rec.rssiDbm.toLong())
                stmtBle.bindLong(5, rec.txPower.toLong())
                stmtBle.bindLong(6, rec.primaryPhy.toLong())
                stmtBle.bindLong(7, rec.connectable.toLong())
                stmtBle.bindString(8, rec.mfrIds)
                stmtBle.executeInsert()
            }
            is DbRecord.BtClassic -> {
                stmtBtClassic.clearBindings()
                stmtBtClassic.bindLong(1, rec.wallTimeMs)
                stmtBtClassic.bindString(2, rec.mac)
                stmtBtClassic.bindString(3, rec.name)
                stmtBtClassic.bindLong(4, rec.rssiDbm.toLong())
                stmtBtClassic.bindLong(5, rec.deviceType.toLong())
                stmtBtClassic.executeInsert()
            }
            is DbRecord.CellRf -> {
                stmtCell.clearBindings()
                stmtCell.bindLong(1, rec.wallTimeMs)
                stmtCell.bindString(2, rec.source)
                stmtCell.bindLong(3, rec.subId.toLong())
                stmtCell.bindString(4, rec.rat)
                stmtCell.bindLong(5, rec.registered.toLong())
                stmtCell.bindString(6, rec.mcc)
                stmtCell.bindString(7, rec.mnc)
                stmtCell.bindLong(8, rec.tacOrLac)
                stmtCell.bindLong(9, rec.cidOrNci)
                stmtCell.bindLong(10, rec.pciOrPsc.toLong())
                stmtCell.bindLong(11, rec.channelArfcn.toLong())
                stmtCell.bindString(12, rec.bwOrBands)
                stmtCell.bindLong(13, rec.rsrpOrDbm.toLong())
                stmtCell.bindLong(14, rec.rsrq.toLong())
                stmtCell.bindLong(15, rec.sinr.toLong())
                stmtCell.bindLong(16, rec.level.toLong())
                stmtCell.executeInsert()
            }
            is DbRecord.AudioSeg -> {
                stmtAudio.clearBindings()
                stmtAudio.bindLong(1, rec.startMs)
                stmtAudio.bindLong(2, rec.endMs)
                stmtAudio.bindString(3, rec.fileName)
                stmtAudio.bindString(4, rec.format)
                stmtAudio.bindLong(5, rec.channels.toLong())
                stmtAudio.bindLong(6, rec.sampleRate.toLong())
                stmtAudio.bindString(7, rec.encoderName)
                stmtAudio.bindLong(8, rec.hwAccelerated.toLong())
                stmtAudio.bindLong(9, rec.bytes)
                stmtAudio.executeInsert()
            }
        }
    }

    fun close() {
        if (!running.compareAndSet(true, false)) return
        writerThread.interrupt()
        runCatching { writerThread.join(5_000L) }
        runCatching {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }
        runCatching { stmtImu.close() }
        runCatching { stmtLoc.close() }
        runCatching { stmtGnss.close() }
        runCatching { stmtGnssMeas.close() }
        runCatching { stmtGnssNav.close() }
        runCatching { stmtWifi.close() }
        runCatching { stmtWifiRtt.close() }
        runCatching { stmtBle.close() }
        runCatching { stmtBtClassic.close() }
        runCatching { stmtCell.close() }
        runCatching { stmtAudio.close() }
        runCatching { db.close() }
    }
}
