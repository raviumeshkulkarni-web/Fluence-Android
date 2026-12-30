package com.groq.voicetyper.offline.tinyasr

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Downloads, SHA-256 verifies, decompresses, and manages the flagship
 * Telegram TinyASR English pack (en-ru-uk, ~31.9 MiB gzipped) plus
 * Silero VAD v5/v6 (~1.9 MiB gzipped), which tinyasr requires.
 */
object TinyAsrModelManager {
    const val MODEL_DIR_NAME = "tinyasr_en_ru_uk"
    const val ARCHIVE_FILENAME = "en-ru-uk.tzf.gz"
    const val MODEL_FILENAME = "en-ru-uk.tzf"
    const val VAD_ARCHIVE_FILENAME = "silero_vad.onnx.gz"
    const val VAD_FILENAME = "silero_vad.onnx"
    internal const val VERIFIED_MARKER = ".verified"

    // Guard against corrupted or maliciously huge gzip payloads.
    private const val MAX_DECOMPRESSED_BYTES = 256L * 1024L * 1024L
    private const val MAX_VAD_DECOMPRESSED_BYTES = 16L * 1024L * 1024L
    private const val MIN_MODEL_BYTES = 20L * 1024L * 1024L
    private const val MIN_VAD_BYTES = 1_000_000L

    internal var downloadUrl =
        "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/en-ru-uk.tzf.gz"
    internal var expectedArchiveSha256 =
        "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"
    internal var expectedArchiveBytes = 33_400_935L

    internal var vadDownloadUrl =
        "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz"
    internal var expectedVadArchiveSha256 =
        "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"
    internal var expectedVadArchiveBytes = 1_936_861L

    data class DownloadProgress(
        val state: DownloadState,
        val bytesDownloaded: Long = 0,
        val totalBytes: Long = 0,
        val errorMessage: String? = null
    )

    enum class DownloadState {
        IDLE, DOWNLOADING, VERIFYING, COMPLETED, FAILED, CANCELLED
    }

    private val _progress = MutableStateFlow(DownloadProgress(DownloadState.IDLE))
    val progress: StateFlow<DownloadProgress> = _progress.asStateFlow()

    private val isCancelled = AtomicBoolean(false)
    private var activeCall: okhttp3.Call? = null
    private val okHttpClient = OkHttpClient()

    fun getModelDir(context: Context): File = File(context.filesDir, MODEL_DIR_NAME)

    fun isModelReadySync(context: Context): Boolean {
        val state = _progress.value.state
        if (state == DownloadState.DOWNLOADING || state == DownloadState.VERIFYING) return false
        val dir = getModelDir(context)
        val modelFile = File(dir, MODEL_FILENAME)
        val vadFile = File(dir, VAD_FILENAME)
        return modelFile.exists() && modelFile.length() > MIN_MODEL_BYTES &&
            vadFile.exists() && vadFile.length() > MIN_VAD_BYTES &&
            isVerifiedByMarker(dir)
    }

    suspend fun isModelReady(context: Context): Boolean = withContext(Dispatchers.IO) {
        val state = _progress.value.state
        if (state == DownloadState.DOWNLOADING || state == DownloadState.VERIFYING) return@withContext false
        val dir = getModelDir(context)
        val modelFile = File(dir, MODEL_FILENAME)
        val vadFile = File(dir, VAD_FILENAME)
        if (!modelFile.exists() || modelFile.length() <= MIN_MODEL_BYTES) return@withContext false
        if (!vadFile.exists() || vadFile.length() <= MIN_VAD_BYTES) return@withContext false
        isVerifiedByMarker(dir)
    }

    fun getModelSizeOnDisk(context: Context): Long {
        val dir = getModelDir(context)
        if (!dir.exists()) return 0L
        return dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    suspend fun downloadModel(context: Context) = withContext(Dispatchers.IO) {
        if (_progress.value.state == DownloadState.DOWNLOADING ||
            _progress.value.state == DownloadState.VERIFYING
        ) return@withContext

        isCancelled.set(false)
        val dir = getModelDir(context)
        if (!dir.exists()) dir.mkdirs()

        val tempGz = File(dir, "$ARCHIVE_FILENAME.tmp")
        val tempModel = File(dir, "$MODEL_FILENAME.tmp")
        val tempVadGz = File(dir, "$VAD_ARCHIVE_FILENAME.tmp")
        val tempVad = File(dir, "$VAD_FILENAME.tmp")
        val finalModel = File(dir, MODEL_FILENAME)
        val finalVad = File(dir, VAD_FILENAME)
        val markerFile = File(dir, VERIFIED_MARKER)

        try {
            markerFile.delete()
            tempGz.delete()
            tempModel.delete()
            tempVadGz.delete()
            tempVad.delete()

            val totalAll = expectedArchiveBytes + expectedVadArchiveBytes
            var cumulativeDownloaded = 0L

            fun fetchVerifyDecompress(
                url: String,
                expectedSha: String,
                expectedDownloadBytes: Long,
                gzFile: File,
                outTmp: File,
                outFinal: File,
                maxDecompressed: Long
            ) {
                _progress.value = DownloadProgress(
                    state = DownloadState.DOWNLOADING,
                    bytesDownloaded = cumulativeDownloaded,
                    totalBytes = totalAll
                )

                val maxDownloadBytes = expectedDownloadBytes * 2L
                val request = Request.Builder().url(url).build()
                val call = okHttpClient.newCall(request)
                activeCall = call

                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} downloading ${outFinal.name}")
                    }
                    val body = response.body ?: throw IOException("Empty response body for ${outFinal.name}")
                    val hasher = MessageDigest.getInstance("SHA-256")
                    var fileBytes = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(gzFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            var read: Int
                            while (input.read(buf).also { read = it } != -1) {
                                if (isCancelled.get()) throw InterruptedException("Cancelled")
                                fileBytes += read
                                if (fileBytes > maxDownloadBytes) {
                                    throw IOException("Download for ${outFinal.name} exceeded size cap")
                                }
                                output.write(buf, 0, read)
                                hasher.update(buf, 0, read)
                                cumulativeDownloaded += read
                                _progress.value = DownloadProgress(
                                    state = DownloadState.DOWNLOADING,
                                    bytesDownloaded = cumulativeDownloaded.coerceAtMost(totalAll),
                                    totalBytes = totalAll
                                )
                            }
                        }
                    }

                    _progress.value = DownloadProgress(
                        state = DownloadState.VERIFYING,
                        bytesDownloaded = cumulativeDownloaded.coerceAtMost(totalAll),
                        totalBytes = totalAll
                    )

                    val actualSha = hasher.digest().joinToString("") { "%02x".format(it) }
                    if (actualSha != expectedSha) {
                        throw SecurityException(
                            "Checksum mismatch for ${outFinal.name}: expected ${expectedSha.take(12)}…, got ${actualSha.take(12)}…"
                        )
                    }
                }

                var written = 0L
                GZIPInputStream(FileInputStream(gzFile)).use { gz ->
                    FileOutputStream(outTmp).use { out ->
                        val buf = ByteArray(16 * 1024)
                        var read: Int
                        while (gz.read(buf).also { read = it } != -1) {
                            if (isCancelled.get()) throw InterruptedException("Cancelled")
                            written += read
                            if (written > maxDecompressed) {
                                throw IOException("Decompressed ${outFinal.name} exceeded size cap")
                            }
                            out.write(buf, 0, read)
                        }
                    }
                }
                gzFile.delete()

                if (outFinal.exists()) outFinal.delete()
                if (!outTmp.renameTo(outFinal)) {
                    throw IOException("Failed to move verified ${outFinal.name} into place")
                }
            }

            fetchVerifyDecompress(
                downloadUrl,
                expectedArchiveSha256,
                expectedArchiveBytes,
                tempGz,
                tempModel,
                finalModel,
                MAX_DECOMPRESSED_BYTES
            )
            fetchVerifyDecompress(
                vadDownloadUrl,
                expectedVadArchiveSha256,
                expectedVadArchiveBytes,
                tempVadGz,
                tempVad,
                finalVad,
                MAX_VAD_DECOMPRESSED_BYTES
            )

            writeVerifiedMarker(
                dir,
                expectedArchiveSha256,
                expectedVadArchiveSha256,
                finalModel.length(),
                finalVad.length()
            )
            _progress.value = DownloadProgress(
                state = DownloadState.COMPLETED,
                bytesDownloaded = totalAll,
                totalBytes = totalAll
            )
        } catch (_: InterruptedException) {
            tempGz.delete()
            tempModel.delete()
            tempVadGz.delete()
            tempVad.delete()
            _progress.value = DownloadProgress(state = DownloadState.CANCELLED)
        } catch (e: Exception) {
            tempGz.delete()
            tempModel.delete()
            tempVadGz.delete()
            tempVad.delete()
            if (isCancelled.get()) {
                _progress.value = DownloadProgress(state = DownloadState.CANCELLED)
            } else {
                _progress.value = DownloadProgress(
                    state = DownloadState.FAILED,
                    errorMessage = e.localizedMessage ?: "Download failed"
                )
            }
        } finally {
            activeCall = null
        }
    }

    fun cancelDownload() {
        isCancelled.set(true)
        activeCall?.cancel()
    }

    suspend fun deleteModel(context: Context) = withContext(Dispatchers.IO) {
        cancelDownload()
        val dir = getModelDir(context)
        if (dir.exists()) dir.deleteRecursively()
        _progress.value = DownloadProgress(state = DownloadState.IDLE)
    }

    internal fun writeVerifiedMarker(
        dir: File,
        archiveSha256: String,
        vadArchiveSha256: String,
        modelSize: Long,
        vadSize: Long
    ) {
        File(dir, VERIFIED_MARKER).writeText(
            "$archiveSha256\n$vadArchiveSha256\n$modelSize\n$vadSize\n"
        )
    }

    internal fun isVerifiedByMarker(dir: File): Boolean {
        return try {
            val marker = File(dir, VERIFIED_MARKER)
            val modelFile = File(dir, MODEL_FILENAME)
            val vadFile = File(dir, VAD_FILENAME)
            if (!marker.exists() || !modelFile.exists() || !vadFile.exists()) return false
            val lines = marker.readLines()
            if (lines.size < 4) return false
            val sha = lines[0].trim()
            val vadSha = lines[1].trim()
            val expectedModelSize = lines[2].trim().toLongOrNull() ?: return false
            val expectedVadSize = lines[3].trim().toLongOrNull() ?: return false
            sha == expectedArchiveSha256 &&
                vadSha == expectedVadArchiveSha256 &&
                modelFile.length() == expectedModelSize &&
                vadFile.length() == expectedVadSize
        } catch (_: IOException) {
            false
        }
    }
}
