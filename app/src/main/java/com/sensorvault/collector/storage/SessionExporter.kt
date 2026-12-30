package com.sensorvault.collector.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Environment
import android.provider.MediaStore
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Streaming, zero-OOM .tar.zst exporter using ZstdOutputStream + TarArchiveOutputStream.
 * Checkpoints SQLite WAL before archiving so the exported database is self-contained.
 */
object SessionExporter {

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
                    TarArchiveOutputStream(zos).use { tos ->
                        tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                        tos.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

                        sessionDir.walkTopDown().forEach { f ->
                            if (f.isFile && !f.name.endsWith("-shm") && !f.name.endsWith("-wal")) {
                                val rel = "${sessionDir.name}/${f.relativeTo(sessionDir).invariantSeparatorsPath}"
                                val entry = TarArchiveEntry(f, rel)
                                tos.putArchiveEntry(entry)
                                BufferedInputStream(FileInputStream(f), 64 * 1024).use { bis ->
                                    while (true) {
                                        val n = bis.read(copyBuf)
                                        if (n <= 0) break
                                        tos.write(copyBuf, 0, n)
                                    }
                                }
                                tos.closeArchiveEntry()
                                fileCount++
                            }
                        }
                        tos.finish()
                    }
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
