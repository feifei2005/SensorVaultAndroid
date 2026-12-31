package com.sensorvault.collector.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Environment
import android.provider.MediaStore
import com.github.luben.zstd.ZstdOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * Streaming, zero-OOM .tar.zst exporter using ZstdOutputStream + a zero-dependency
 * POSIX USTAR / PAX TAR writer (avoids Apache commons-compress / commons-codec
 * BootClassLoader conflicts on Android).
 * Checkpoints SQLite WAL before archiving so the exported database is self-contained.
 */
object SessionExporter {

    private const val TAR_BLOCK_SIZE = 512
    private const val MAX_USTAR_SIZE = 0x1FFFFFFFFL // 8 GiB - 1 (11 octal digits)

    data class ExportResult(
        val archiveFile: File,
        val downloadsDisplayName: String?,
        val fileCount: Int,
        val compressedBytes: Long
    )

    fun exportSessionToTarZst(context: Context, sessionDir: File, zstdLevel: Int = 3): ExportResult {
        require(sessionDir.exists() && sessionDir.isDirectory) { "会话目录不存在" }

        // Checkpoint SQLite WAL so sensor_data.db contains latest committed transactions
        val dbFile = File(sessionDir, "sensor_data.db")
        if (dbFile.exists()) {
            runCatching {
                SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                    db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                }
            }
        }

        val exportDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "Exports").apply { mkdirs() }
        val outName = "${sessionDir.name}.tar.zst"
        val outFile = File(exportDir, outName)

        var fileCount = 0
        val copyBuf = ByteArray(64 * 1024)

        FileOutputStream(outFile).use { fos ->
            BufferedOutputStream(fos, 64 * 1024).use { bos ->
                ZstdOutputStream(bos, zstdLevel).use { zos ->
                    sessionDir.walkTopDown().forEach { f ->
                        if (f.isFile && !f.name.endsWith("-shm") && !f.name.endsWith("-wal")) {
                            val rel = "${sessionDir.name}/${f.relativeTo(sessionDir).invariantSeparatorsPath}"
                            writeFileTarEntry(zos, f, rel, copyBuf)
                            fileCount++
                        }
                    }
                    // Standard TAR end-of-archive marker: two 512-byte zero blocks
                    zos.write(ByteArray(TAR_BLOCK_SIZE * 2))
                    zos.flush()
                }
            }
        }

        val dlName = copyToPublicDownloads(context, outFile, outName)
        return ExportResult(
            archiveFile = outFile,
            downloadsDisplayName = dlName,
            fileCount = fileCount,
            compressedBytes = outFile.length()
        )
    }

    private fun writeFileTarEntry(out: OutputStream, file: File, entryPath: String, copyBuf: ByteArray) {
        val fileSize = file.length().coerceAtLeast(0L)
        val mtimeSec = (file.lastModified() / 1000L).coerceAtLeast(0L)
        val pathBytes = entryPath.toByteArray(StandardCharsets.UTF_8)
        val hasNonAscii = pathBytes.any { (it.toInt() and 0x80) != 0 }
        val needsPaxPath = pathBytes.size > 100 || hasNonAscii
        val needsPaxSize = fileSize > MAX_USTAR_SIZE

        if (needsPaxPath || needsPaxSize) {
            val paxPayload = buildString {
                if (needsPaxPath) append(formatPaxRecord("path", entryPath))
                if (needsPaxSize) append(formatPaxRecord("size", fileSize.toString()))
            }.toByteArray(StandardCharsets.UTF_8)

            val paxHeaderName = "PaxHeaders.0/" + entryPath.filter { it.code in 0x20..0x7E && it != '/' }.takeLast(80).ifEmpty { "entry" }
            val paxHeader = buildUstarHeader(
                name = paxHeaderName,
                size = paxPayload.size.toLong(),
                mtimeSec = mtimeSec,
                typeFlag = 'x'.code.toByte()
            )
            out.write(paxHeader)
            out.write(paxPayload)
            writePadding(out, paxPayload.size.toLong())
        }

        val headerName = if (pathBytes.size <= 100 && !hasNonAscii) {
            entryPath
        } else {
            entryPath.filter { it.code in 0x20..0x7E }.take(99).ifEmpty { "file" }
        }
        val ustarSize = if (needsPaxSize) 0L else fileSize
        val header = buildUstarHeader(
            name = headerName,
            size = ustarSize,
            mtimeSec = mtimeSec,
            typeFlag = '0'.code.toByte()
        )
        out.write(header)

        var remaining = fileSize
        BufferedInputStream(FileInputStream(file), copyBuf.size).use { bis ->
            while (remaining > 0L) {
                val toRead = minOf(copyBuf.size.toLong(), remaining).toInt()
                val n = bis.read(copyBuf, 0, toRead)
                if (n <= 0) break
                out.write(copyBuf, 0, n)
                remaining -= n
            }
        }
        // If file shrank unexpectedly during copy, pad remaining declared bytes with zeros so TAR stays valid
        if (remaining > 0L) {
            val zeros = ByteArray(minOf(copyBuf.size.toLong(), remaining).toInt())
            while (remaining > 0L) {
                val chunk = minOf(zeros.size.toLong(), remaining).toInt()
                out.write(zeros, 0, chunk)
                remaining -= chunk
            }
        }
        writePadding(out, fileSize)
    }

    private fun buildUstarHeader(
        name: String,
        size: Long,
        mtimeSec: Long,
        typeFlag: Byte
    ): ByteArray {
        val hdr = ByteArray(TAR_BLOCK_SIZE)
        putAscii(hdr, 0, 100, name)
        putAscii(hdr, 100, 8, "0000644\u0000")
        putAscii(hdr, 108, 8, "0000000\u0000")
        putAscii(hdr, 116, 8, "0000000\u0000")
        putOctal(hdr, 124, 12, size)
        putOctal(hdr, 136, 12, mtimeSec)
        // Checksum field filled with ASCII spaces prior to calculation
        for (i in 148 until 156) hdr[i] = 0x20
        hdr[156] = typeFlag
        putAscii(hdr, 257, 6, "ustar\u0000")
        putAscii(hdr, 263, 2, "00")
        putAscii(hdr, 265, 32, "root\u0000")
        putAscii(hdr, 297, 32, "root\u0000")
        putAscii(hdr, 329, 8, "0000000\u0000")
        putAscii(hdr, 337, 8, "0000000\u0000")

        var sum = 0
        for (b in hdr) sum += (b.toInt() and 0xFF)
        val chk = String.format(java.util.Locale.US, "%06o\u0000 ", sum)
        putAscii(hdr, 148, 8, chk)
        return hdr
    }

    private fun formatPaxRecord(key: String, value: String): String {
        val body = " $key=$value\n"
        val bodyLen = body.toByteArray(StandardCharsets.UTF_8).size
        var totalLen = bodyLen + 1
        while (true) {
            val digits = totalLen.toString().length
            if (digits + bodyLen == totalLen) break
            totalLen = digits + bodyLen
        }
        return "$totalLen$body"
    }

    private fun putAscii(buf: ByteArray, offset: Int, maxLen: Int, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        val len = minOf(bytes.size, maxLen)
        System.arraycopy(bytes, 0, buf, offset, len)
    }

    private fun putOctal(buf: ByteArray, offset: Int, fieldLen: Int, value: Long) {
        val octal = java.lang.Long.toOctalString(value.coerceAtLeast(0L))
        val digits = fieldLen - 1
        val padded = octal.padStart(digits, '0').takeLast(digits) + "\u0000"
        putAscii(buf, offset, fieldLen, padded)
    }

    private fun writePadding(out: OutputStream, byteCount: Long) {
        val rem = (byteCount % TAR_BLOCK_SIZE).toInt()
        if (rem != 0) {
            out.write(ByteArray(TAR_BLOCK_SIZE - rem))
        }
    }

    private fun copyToPublicDownloads(context: Context, src: File, fileName: String): String? {
        return runCatching {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/zstd")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SensorVault")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(src).use { inp ->
                    inp.copyTo(out, 64 * 1024)
                }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Download/SensorVault/$fileName"
        }.getOrNull()
    }
}
