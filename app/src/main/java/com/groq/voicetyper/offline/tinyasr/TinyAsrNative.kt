package com.groq.voicetyper.offline.tinyasr

import com.groq.voicetyper.offline.RecognizerEngine
import org.json.JSONArray
import java.io.File

/**
 * JNI binding to the prebuilt arm64-v8a libtinyasr_jni.so built from
 * pinned dkaraush/tinyasr (c2e03f26442ab2e4b9e14c3919a85eede2f86d84).
 */
internal object TinyAsrNative {
    init {
        System.loadLibrary("tinyasr_jni")
    }

    external fun nativeLoad(asrPath: String, vadPath: String, numThreads: Int): Long
    external fun nativeTranscribeJson(handle: Long, samples: FloatArray, lang: String, beam: Int): String
    external fun nativeFree(handle: Long)
}

/**
 * Parses tinyasr_file_next JSON arrays wrapped by nativeTranscribeJson
 * (shape: [[{"text":"Hello","start":0.1,"end":0.3}, ...], ...]).
 * Pure JVM helper so unit tests run without loading the native .so.
 */
internal fun parseTinyAsrPiecesJson(rawJson: String): String {
    if (rawJson.isBlank()) return ""
    val outer = JSONArray(rawJson)
    val sb = StringBuilder()
    for (i in 0 until outer.length()) {
        val piece = outer.optJSONArray(i) ?: continue
        for (j in 0 until piece.length()) {
            val word = piece.optJSONObject(j) ?: continue
            val text = word.optString("text", "")
            if (text.isEmpty()) continue
            val join = word.optBoolean("join", false)
            if (text == "\n" || text == "\n\n") {
                sb.append(text)
            } else if (join || text.startsWith(" ") || sb.isEmpty() || sb.last().isWhitespace()) {
                sb.append(text)
            } else {
                sb.append(' ').append(text)
            }
        }
    }
    return sb.toString().trim()
}

/**
 * RecognizerEngine implementation backed by Telegram TinyASR (en-ru-uk, English mode).
 * Thread safety is enforced by OfflineTranscriber's Mutex.
 */
class TinyAsrRecognizerEngine(
    private val language: String = "en",
    private val beamWidth: Int = 4
) : RecognizerEngine {
    private var handle: Long = 0L

    override fun initialize(modelDir: String, numThreads: Int) {
        val asrFile = File(modelDir, TinyAsrModelManager.MODEL_FILENAME)
        val vadFile = File(modelDir, TinyAsrModelManager.VAD_FILENAME)
        check(asrFile.exists()) { "TinyASR model file missing: ${asrFile.name}" }
        check(vadFile.exists()) { "Silero VAD file missing for TinyASR: ${vadFile.name}" }

        handle = TinyAsrNative.nativeLoad(
            asrFile.absolutePath,
            vadFile.absolutePath,
            numThreads.coerceIn(1, 4)
        )
        check(handle != 0L) { "TinyASR failed to load model" }
    }

    override fun transcribe(samples: FloatArray, sampleRate: Int): String {
        val h = handle
        if (h == 0L || samples.isEmpty()) return ""
        val json = TinyAsrNative.nativeTranscribeJson(h, samples, language, beamWidth)
        return parseTinyAsrPiecesJson(json)
    }

    override fun release() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            TinyAsrNative.nativeFree(h)
        }
    }
}
