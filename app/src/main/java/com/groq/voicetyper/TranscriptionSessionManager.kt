package com.groq.voicetyper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.groq.voicetyper.offline.ModelAssetManager
import com.groq.voicetyper.offline.OfflineEngineType
import com.groq.voicetyper.offline.OfflinePipelineProvider
import com.groq.voicetyper.offline.OfflinePreferences
import com.groq.voicetyper.offline.OfflineTranscriber
import com.groq.voicetyper.history.HistoryRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

enum class OfflineEngineState {
    UNLOADED,
    LOADING,
    READY
}

interface SessionListener {
    fun onTranscription(text: String)
    fun onCommand(command: CommandResult, contextText: String)
    fun getContextText(): String
    fun onError(message: String)
    fun onPartialTranscription(text: String) {}
}

/**
 * Why a running session was cancelled. Drives post-teardown persistence:
 * [USER_DISCARD] is an explicit user action (X); [PRIVACY_GUARD] is enforced
 * fail-closed exclusion; [INCIDENTAL] is system-driven churn (service stop,
 * IME destroy, audio reroute, focus loss). Incidental teardown salvages a
 * completed transcript into history; the other two never persist.
 */
enum class CancelReason {
    USER_DISCARD,
    PRIVACY_GUARD,
    INCIDENTAL
}

object TranscriptionSessionManager {
    private const val TAG = "TranscriptionSessionMgr"

    private enum class SessionOwner { IME, BUBBLE }

    @Volatile
    private var sessionOwner = SessionOwner.BUBBLE

    private var audioRecorder: AudioRecorder? = null
    @Volatile
    private var currentListener: SessionListener? = null

    private val _recordingState = MutableStateFlow(RecordingState.IDLE)
    val recordingState: StateFlow<RecordingState> = _recordingState.asStateFlow()

    private val _isAgentMode = MutableStateFlow(false)
    val isAgentMode: StateFlow<Boolean> = _isAgentMode.asStateFlow()

    /**
     * Active custom agent id for the running session, set by the agent
     * dropdown. Null means the default agent from settings, which itself
     * falls back to built-in. Read at deliver time so mid-recording
     * switches apply.
     */
    @Volatile
    var activeAgentId: String? = null

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _offlineEngineState = MutableStateFlow(OfflineEngineState.UNLOADED)
    val offlineEngineState: StateFlow<OfflineEngineState> = _offlineEngineState.asStateFlow()

    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val _partialText = MutableStateFlow("")
    val partialText: StateFlow<String> = _partialText.asStateFlow()

    private var streamingAudioCapture: com.groq.voicetyper.streaming.StreamingAudioCapture? = null
    private var streamingTranscriber: com.groq.voicetyper.streaming.StreamingTranscriber? = null
    private var streamingCollectJob: Job? = null
    private var activeStreaming = false


    // This scope lives for the entire app process lifetime. We never cancel it,
    // because TranscriptionSessionManager is a process-level singleton object.
    // Individual sessions are managed through job cancellation, not scope cancellation.
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private val errorResetRunnable = Runnable {
        if (_recordingState.value == RecordingState.ERROR) {
            _recordingState.value = RecordingState.IDLE
            _errorMessage.value = null
            currentListener = null
        }
    }

    private var appContext: Context? = null
    private var noisyReceiver: BroadcastReceiver? = null
    private var micPrivacyWatcher: com.groq.voicetyper.audio.MicPrivacyWatcher? = null

    private var amplitudeCollectJob: Job? = null
    private var engineStateCollectJob: Job? = null
    private var modelErrorCollectJob: Job? = null
    private var preWarmJob: Job? = null
    private var activeOffline = false
    @Volatile
    private var activeEngineType: OfflineEngineType? = null
    private var recordingStartTimestampMs = 0L
    @Volatile
    private var lastAudibleFrameMs = 0L
    private val offlineTextAccumulator = StringBuilder()

    /** Delay before retrying a streaming mic start (mic may be transiently held). */
    internal const val MIC_START_RETRY_DELAY_MS = 400L

    /** How long to wait for a Final/Error/Closed after stopAndFinalize before force-teardown. */
    internal const val STREAMING_FINALIZE_TIMEOUT_MS = 5_000L
    /** Mistral's realtime endpoint only serves realtime-compatible models. */
    private const val MISTRAL_STREAMING_MODEL = "voxtral-mini-realtime-latest"


    // Monotonic session id. startRecordingInternal increments it; async cleanup
    // (offline force-release on cancel) captures it and bails if a newer session
    // started, so a stale teardown never stops a freshly-started session's capture.
    @Volatile
    private var sessionGeneration = 0L

    /**
     * Cancellation cause of the torn-down session, read at delivery time by the
     * in-flight transcript salvage path. Set by cancelSessionInternal/destroy,
     * cleared at every session start (before any early return) and in
     * completeWithoutExternalDelivery, so a stale reason can never leak into a
     * later session's decision.
     */
    @Volatile
    private var sessionDiscardReason: CancelReason? = null

    /**
     * Slice V1 (rules-only app-aware formatting): package hint captured at
     * session start for the formatting gate. Written unconditionally on every
     * start (including null) so a stale package can never leak across sessions.
     * Privacy exclusion checks stay first and untouched in startRecordingInternal.
     */
    @Volatile
    private var activeTargetPackage: String? = null

    /**
     * Masked input-type variation (InputType TYPE_MASK_VARIATION) captured
     * from the IME's EditorInfo at session start. Null on the bubble path
     * (no EditorInfo). The resolver then relies on package defaults.
     * Written unconditionally on every start so stale values never leak.
     */
    @Volatile
    private var activeInputVariation: Int? = null

    /**
     * Slice V1 formatting gate (transcription sessions only). Identity when
     * the master switch is OFF (the default), so behavior is unchanged unless
     * the user opts in. Never called for agent sessions: command text must
     * reach the command pipeline verbatim, so callers branch on agent mode
     * before entering any post-processing.
     */
    private fun applyDeterministicFormatting(context: Context, text: String): String {
        return try {
            com.groq.voicetyper.formatting.AppAwareFormatter.maybeFormat(
                context,
                activeTargetPackage,
                text,
                activeInputVariation
            )
        } catch (_: Exception) {
            text
        }
    }

    /**
     * Transcription-only post-processing: dictionary -> AI cleanup
     * (online-only) -> V1 deterministic rules. Agent sessions must never
     * enter here: callers branch on agent mode first and pass command text
     * through verbatim, so AI post-processing is strictly a transcription
     * concern and unrelated to Agent Mode at code level.
     *
     * Identity when cleanup is OFF (default) or when [isOfflineActive]
     * (offline stays truly offline; V1 rules still apply). Never throws;
     * any failure returns the input for V1.
     */
    private suspend fun applyTranscriptionPostProcessing(
        context: Context,
        dictedText: String,
        isOfflineActive: Boolean
    ): String {
        return try {
            // Per-app AI style wins when set. Otherwise the fixed Auto
            // default applies to every unassigned app: never user-selected,
            // never stored, decoupled from the deterministic buckets.
            val aiStyleId = try {
                com.groq.voicetyper.cleanup.AiCleanupPreferences.styleForPackage(context, activeTargetPackage)
            } catch (_: Exception) {
                null
            }
            val cleaned = if (!aiStyleId.isNullOrBlank()) {
                if (com.groq.voicetyper.cleanup.AiCleanupPreferences.isBuiltIn(aiStyleId)) {
                    val style = com.groq.voicetyper.cleanup.CleanupProcessor.styleForName(aiStyleId)
                    com.groq.voicetyper.cleanup.CleanupProcessor.maybeCleanup(
                        context,
                        dictedText,
                        style,
                        isOfflineActive = isOfflineActive
                    )
                } else {
                    val hint = try {
                        // `available` is load-bearing, not defensive. Before the B1
                        // display/runnable split this list WAS the runnable set, so a
                        // legacy style simply did not appear here. It now returns
                        // the DISPLAY set, so without this check a legacy style's
                        // hint would be sent to the LLM under a signed-in identity.
                        //
                        // `styleForPackage` above is NOT a substitute gate: it is a
                        // separate, earlier read of the same data, so a sign-in or
                        // sync pass landing between the two would let it approve an
                        // id that this read then reports as unavailable.
                        com.groq.voicetyper.cleanup.AiCleanupPreferences.loadCustomStyles(context)
                            .firstOrNull { it.id == aiStyleId && it.available }?.hint
                    } catch (_: Exception) {
                        null
                    }
                    if (hint.isNullOrBlank()) {
                        // Deleted custom style: fall back to the Auto default.
                        com.groq.voicetyper.cleanup.CleanupProcessor.maybeCleanup(
                            context,
                            dictedText,
                            com.groq.voicetyper.cleanup.CleanupStyle.AUTO,
                            isOfflineActive = isOfflineActive
                        )
                    } else {
                        com.groq.voicetyper.cleanup.CleanupProcessor.maybeCleanupWithCustom(
                            context,
                            dictedText,
                            com.groq.voicetyper.cleanup.CleanupStyle.PROOFREAD,
                            customHint = hint,
                            isOfflineActive = isOfflineActive
                        )
                    }
                }
            } else {
                // Auto: fixed default cleanup for all unassigned apps.
                com.groq.voicetyper.cleanup.CleanupProcessor.maybeCleanup(
                    context,
                    dictedText,
                    com.groq.voicetyper.cleanup.CleanupStyle.AUTO,
                    isOfflineActive = isOfflineActive
                )
            }
            applyDeterministicFormatting(context, cleaned)
        } catch (_: Exception) {
            try {
                applyDeterministicFormatting(context, dictedText)
            } catch (_: Exception) {
                dictedText
            }
        }
    }

    private fun isEngineModelReady(context: Context, engineType: OfflineEngineType): Boolean {
        return when (engineType) {
            OfflineEngineType.SENSEVOICE -> ModelAssetManager.isModelReadySync(context)
            OfflineEngineType.TINYASR_EN_RU_UK -> com.groq.voicetyper.offline.tinyasr.TinyAsrModelManager.isModelReadySync(context)
            OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING -> com.groq.voicetyper.offline.v2.MoonshineV2ModelManager.isModelReadySync(context, com.groq.voicetyper.offline.v2.MoonshineV2ModelType.SMALL)
            OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING -> com.groq.voicetyper.offline.v2.MoonshineV2ModelManager.isModelReadySync(context, com.groq.voicetyper.offline.v2.MoonshineV2ModelType.MEDIUM)
        }
    }

    private fun getModelDir(context: Context, engineType: OfflineEngineType): File {
        return when (engineType) {
            OfflineEngineType.SENSEVOICE -> ModelAssetManager.getModelDir(context)
            OfflineEngineType.TINYASR_EN_RU_UK -> com.groq.voicetyper.offline.tinyasr.TinyAsrModelManager.getModelDir(context)
            OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING -> com.groq.voicetyper.offline.v2.MoonshineV2ModelManager.getModelDir(context, com.groq.voicetyper.offline.v2.MoonshineV2ModelType.SMALL)
            OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING -> com.groq.voicetyper.offline.v2.MoonshineV2ModelManager.getModelDir(context, com.groq.voicetyper.offline.v2.MoonshineV2ModelType.MEDIUM)
        }
    }

    private fun getModelName(engineType: OfflineEngineType): String {
        return when (engineType) {
            OfflineEngineType.SENSEVOICE -> "sensevoice-small"
            OfflineEngineType.TINYASR_EN_RU_UK -> "tinyasr-en-ru-uk"
            OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING -> "moonshine-v2-small-streaming"
            OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING -> "moonshine-v2-medium-streaming"
        }
    }

    @Synchronized
    private fun initRecorder(context: Context) {
        if (audioRecorder == null) {
            audioRecorder = AudioRecorder(context.applicationContext)
        }
    }

    fun preWarmOfflinePipeline(context: Context) {
        val isOfflineMode = OfflinePreferences.isOfflineModeEnabled(context)
        val engineType = OfflinePreferences.getEngineType(context)
        if (!isOfflineMode || !isEngineModelReady(context, engineType)) return
        preWarmJob?.cancel()
        preWarmJob = scope.launch {
            delay(600) // Let entry animations finish
            withContext(Dispatchers.IO) {
                try {
                    if (engineType.isStreaming) {
                        val type = when (engineType) {
                            OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING -> com.groq.voicetyper.offline.v2.MoonshineV2ModelType.SMALL
                            OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING -> com.groq.voicetyper.offline.v2.MoonshineV2ModelType.MEDIUM
                            else -> null
                        }
                        if (type != null) {
                            com.groq.voicetyper.offline.v2.MoonshineV2ResidentManager.prewarm(context, type)
                        }
                    } else {
                        val modelDir = getModelDir(context, engineType).absolutePath
                        val pipeline = OfflinePipelineProvider.getInstance(context, engineType)
                        pipeline.initialize(modelDir)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Pre-initialization of offline pipeline failed", e)
                } catch (e: Error) {
                    Log.e(TAG, "FATAL: Pre-warm hit a JNI/native error. Disabling offline mode.", e)
                }
            }
        }
    }

    fun cancelPreWarm() {
        preWarmJob?.cancel()
        preWarmJob = null
    }

    fun startRecording(
        context: Context,
        isOffline: Boolean,
        agentMode: Boolean,
        listener: SessionListener,
        targetPackage: String? = null,
        inputTypeVariation: Int? = null
    ) {
        startRecordingInternal(context, isOffline, agentMode, listener, SessionOwner.BUBBLE, targetPackage, inputTypeVariation)
    }

    internal fun startImeRecording(
        context: Context,
        isOffline: Boolean,
        agentMode: Boolean,
        listener: SessionListener,
        targetPackage: String? = null,
        inputTypeVariation: Int? = null
    ) {
        startRecordingInternal(context, isOffline, agentMode, listener, SessionOwner.IME, targetPackage, inputTypeVariation)
    }

    private fun startRecordingInternal(
        context: Context,
        isOffline: Boolean,
        agentMode: Boolean,
        listener: SessionListener,
        owner: SessionOwner,
        targetPackage: String?,
        inputTypeVariation: Int? = null
    ) {
        // Reset before any early return so a previous session's discard reason
        // (user X or privacy) can never suppress the salvage path of a later
        // torn-down session.
        sessionDiscardReason = null
        activeTargetPackage = targetPackage
        activeInputVariation = inputTypeVariation
        if (PrivacyPreferences.isPackageExcluded(context, targetPackage)) {
            listener.onError("Dictation is unavailable in this app")
            return
        }

        if (_recordingState.value != RecordingState.IDLE && _recordingState.value != RecordingState.ERROR) {
            return
        }
        sessionGeneration++
        sessionOwner = owner
        appContext = context.applicationContext
        cancelPreWarm()
        currentListener = listener
        _errorMessage.value = null
        _isAgentMode.value = agentMode
        // Session starts on the settings default; the dropdown may override
        // it before delivery. Fail safe stays built-in on any error.
        activeAgentId = try {
            com.groq.voicetyper.agent.AgentPreferences.getDefaultAgentId(context)
        } catch (_: Exception) {
            null
        }
        recordingStartTimestampMs = System.currentTimeMillis()
        lastAudibleFrameMs = 0L

        val engineType = OfflinePreferences.getEngineType(context)
        val useOffline = isOffline && !agentMode && isEngineModelReady(context, engineType)
        val sttPreset = SecurityUtils.getSttPreset(context)
        val isStreamingConfigured = SecurityUtils.isStreamingEnabled(context)
        // Agent Mode is orthogonal to the transcription mode: the streaming Final is
        // routed through the same command-processing path as batch (deliverTranscript).
        val useOnlineStreaming = isStreamingConfigured && !isOffline && (sttPreset == "mistral" || sttPreset == "custom")
        val useOfflineStreaming = useOffline && engineType.isStreaming
        val useStreaming = useOnlineStreaming || useOfflineStreaming
        activeStreaming = useStreaming
        activeOffline = if (useStreaming) false else useOffline
        activeEngineType = if (useOffline || useOfflineStreaming) engineType else null
        _partialText.value = ""

        registerNoisyReceiver(context)

        if (useStreaming) {
            startStreamingSessionInternal(context, listener, if (useOfflineStreaming) engineType else null)
        } else if (useOffline) {

            _recordingState.value = RecordingState.RECORDING
            scope.launch {
                try {
                    val pipeline = OfflinePipelineProvider.getInstance(context, engineType)
                    offlineTextAccumulator.setLength(0)
                    pipeline.onTextTranscribed = { text ->
                        val cleanText = text.trim()
                        if (cleanText.isNotEmpty()) {
                            offlineTextAccumulator.append(cleanText).append(" ")
                        }
                    }

                    val modelDir = getModelDir(context, engineType).absolutePath

                    // Collect amplitude and engineState from the offline pipeline
                    amplitudeCollectJob?.cancel()
                    amplitudeCollectJob = scope.launch {
                        pipeline.amplitude.collect {
                            _amplitude.value = it
                            if (it > 0f) {
                                lastAudibleFrameMs = System.currentTimeMillis()
                            }
                        }
                    }

                    engineStateCollectJob?.cancel()
                    engineStateCollectJob = scope.launch {
                        pipeline.engineState.collect { state ->
                            _offlineEngineState.value = when (state) {
                                OfflineTranscriber.EngineState.UNLOADED -> OfflineEngineState.UNLOADED
                                OfflineTranscriber.EngineState.LOADING -> OfflineEngineState.LOADING
                                OfflineTranscriber.EngineState.READY -> OfflineEngineState.READY
                                OfflineTranscriber.EngineState.RELEASING -> OfflineEngineState.UNLOADED
                            }
                        }
                    }

                    // Surface model-level corruption/init failures to IME/bubble UX
                    // instead of silently dropping all offline transcription.
                    modelErrorCollectJob?.cancel()
                    modelErrorCollectJob = scope.launch {
                        pipeline.modelError.collect { error ->
                            if (!error.isNullOrBlank()) {
                                val generation = sessionGeneration
                                if (sessionGeneration == generation) {
                                    showError("Offline transcription unavailable: $error")
                                    unregisterNoisyReceiver(context)
                                    unregisterMicPrivacyCallback(context)
                                    scope.launch {
                                        if (sessionGeneration == generation) {
                                            OfflinePipelineProvider.releaseInstance()
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Guard against a stop/cancel (or focus/noisy loss) that landed while
                    // the pipeline was being spun up. pipeline.start() only checks its own
                    // isRunning flag, so without this check it would start audio capture
                    // even though the session already ended (mic hot with state IDLE).
                    if (_recordingState.value != RecordingState.RECORDING) {
                        amplitudeCollectJob?.cancel()
                        amplitudeCollectJob = null
                        engineStateCollectJob?.cancel()
                        engineStateCollectJob = null
                        modelErrorCollectJob?.cancel()
                        modelErrorCollectJob = null
                        return@launch
                    }

                    pipeline.start(modelDir)
                    registerMicPrivacyCallback(context)
                } catch (e: Exception) {
                    showError("Offline recording start failed: ${e.localizedMessage}")
                } catch (e: Error) {
                    Log.e(TAG, "FATAL: Offline recording hit a JNI/native error", e)
                    showError("Offline engine error. Please restart the app.")
                }
            }
        } else {
            initRecorder(context)
            _offlineEngineState.value = OfflineEngineState.UNLOADED
            
            amplitudeCollectJob?.cancel()
            amplitudeCollectJob = scope.launch {
                audioRecorder?.amplitude?.collect {
                    _amplitude.value = it
                    if (it > 0f) {
                        lastAudibleFrameMs = System.currentTimeMillis()
                    }
                }
            }

            _recordingState.value = RecordingState.RECORDING
            if (!(audioRecorder?.startRecording() ?: false)) {
                amplitudeCollectJob?.cancel()
                amplitudeCollectJob = null
                recordingStartTimestampMs = 0L
                _isAgentMode.value = false
                // Return to a clean IDLE so the next mic tap can start again, and
                // release the noisy resources we just claimed.
                _recordingState.value = RecordingState.IDLE
                unregisterNoisyReceiver(context)
                unregisterMicPrivacyCallback(context)
                showError("Could not start the microphone. Check that microphone permission is granted and try again.")
            } else {
                registerMicPrivacyCallback(context)
            }
        }
    }

    private fun startStreamingSessionInternal(
        context: Context,
        listener: SessionListener,
        offlineEngineType: OfflineEngineType? = null
    ) {
        val generation = sessionGeneration
        _recordingState.value = RecordingState.RECORDING

        val capture = com.groq.voicetyper.streaming.StreamingAudioCapture()
        streamingAudioCapture = capture

        val isOfflineEngine = offlineEngineType != null && offlineEngineType.isStreaming
        val transcriber: com.groq.voicetyper.streaming.StreamingTranscriber = if (isOfflineEngine) {
            com.groq.voicetyper.streaming.MoonshineV2StreamingTranscriber(
                getModelDir(context, offlineEngineType!!),
                offlineEngineType.modelArch
            )
        } else {
            com.groq.voicetyper.streaming.MistralVoxtralTranscriber()
        }
        streamingTranscriber = transcriber

        amplitudeCollectJob?.cancel()
        amplitudeCollectJob = scope.launch {
            capture.amplitude.collect {
                _amplitude.value = it
                if (it > 0f) {
                    lastAudibleFrameMs = System.currentTimeMillis()
                }
            }
        }

        val frameListener = object : com.groq.voicetyper.streaming.StreamingAudioCapture.AudioFrameListener {
            override fun onAudioFrame(pcmBytes: ByteArray, length: Int) {
                if (sessionGeneration == generation && _recordingState.value == RecordingState.RECORDING) {
                    transcriber.sendAudioChunk(pcmBytes, length)
                }
            }

            override fun onCaptureFailed(error: String) {
                // The AudioRecord pipeline died mid-session (startRecording or
                // read failure). Surface the error and tear the session down
                // through the same path as a mic-start failure, so the session
                // cannot stay stuck in RECORDING with a dead capture.
                if (sessionGeneration != generation ||
                    _recordingState.value != RecordingState.RECORDING
                ) return
                scope.launch {
                    withContext(Dispatchers.Main) {
                        if (sessionGeneration == generation) {
                            showError("Microphone capture failed: $error")
                        }
                    }
                    endStreamingSession(context, generation)
                    _recordingState.value = RecordingState.IDLE
                }
            }
        }

        try {
            capture.startCapture(frameListener)
            registerMicPrivacyCallback(context)
        } catch (e: SecurityException) {
            // No permission — fail immediately, never retry.
            Log.e(TAG, "Streaming capture start denied", e)
            scope.launch { failStreamingStart(context, generation) }
        } catch (e: IllegalStateException) {
            // The mic can be transiently held by the HAL right after a process death
            // or force-close. Retry once shortly after; a newer session or a cancel
            // invalidates the retry through the generation/state guards below.
            Log.w(TAG, "Streaming capture start failed, retrying once: ${e.localizedMessage}")
            scope.launch {
                delay(MIC_START_RETRY_DELAY_MS)
                if (sessionGeneration != generation || _recordingState.value != RecordingState.RECORDING) {
                    return@launch
                }
                try {
                    capture.startCapture(frameListener)
                    registerMicPrivacyCallback(context)
                } catch (e2: Exception) {
                    Log.e(TAG, "Streaming capture start failed after retry", e2)
                    failStreamingStart(context, generation)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Streaming capture start failed", e)
            scope.launch { failStreamingStart(context, generation) }
        }

        streamingCollectJob?.cancel()
        streamingCollectJob = scope.launch(Dispatchers.IO) {
            val sttPreset = if (isOfflineEngine) "offline" else SecurityUtils.getSttPreset(context)
            val apiKey = if (isOfflineEngine) "" else (SecurityUtils.getProviderApiKey(context, "stt", sttPreset) ?: "")
            if (!isOfflineEngine && apiKey.isBlank()) {
                withContext(Dispatchers.Main) {
                    if (sessionGeneration == generation) {
                        showError("API Key is missing for STT provider: ${sttPreset.uppercase()}")
                    }
                }
                // Full teardown: without stopping the capture here, it keeps running
                // and a second tap would start a second AudioRecord (two mics active).
                endStreamingSession(context, generation)
                _recordingState.value = RecordingState.IDLE
                return@launch
            }

            val baseUrl = if (isOfflineEngine) "" else SecurityUtils.getSttBaseUrl(context, sttPreset)
            // The stored preset model (e.g. voxtral-mini-latest) is the batch
            // model; Mistral's realtime endpoint requires a realtime-compatible
            // model, so streaming sessions on the Mistral preset always use
            // voxtral-mini-realtime-latest. Custom providers keep their
            // configured model (they must expose a Mistral-compatible realtime
            // endpoint).
            val model = if (isOfflineEngine) {
                getModelName(offlineEngineType!!)
            } else if (sttPreset.equals("mistral", ignoreCase = true)) {
                MISTRAL_STREAMING_MODEL
            } else {
                SecurityUtils.getSttModel(context, sttPreset)
            }
            val language = if (isOfflineEngine) "en" else getEffectiveLanguage(context)

            try {
                transcriber.connect(baseUrl, apiKey, model, language).collect { event ->
                    if (sessionGeneration != generation) return@collect
                    when (event) {
                        is com.groq.voicetyper.streaming.StreamingTranscriptEvent.Partial -> {
                            _partialText.value = event.cumulativeText
                            withContext(Dispatchers.Main) {
                                if (sessionGeneration == generation) {
                                    try {
                                        currentListener?.onPartialTranscription(event.cumulativeText)
                                    } catch (e: Throwable) {
                                        Log.w(TAG, "Error invoking onPartialTranscription listener", e)
                                    }
                                }
                            }
                        }
                        is com.groq.voicetyper.streaming.StreamingTranscriptEvent.Final -> {
                            val rawText = event.finalText.trim()
                            if (rawText.isNotEmpty()) {
                                val tidiedStream = applyVoiceTextCleanup(context, rawText, language)
                                val dicted = com.groq.voicetyper.dictionary.DictionaryTextPostProcessor.process(context, tidiedStream)
                                // Moonshine offline streaming lands here too: gate on
                                // the session's engine so offline stays truly offline.
                                // Agent sessions bypass post-processing entirely:
                                // command text stays verbatim for the agent pipeline.
                                val processedText = if (_isAgentMode.value) dicted
                                else applyTranscriptionPostProcessing(context, dicted, isOfflineActive = isOfflineEngine)
                                val durationMs = if (recordingStartTimestampMs > 0L) {
                                    (System.currentTimeMillis() - recordingStartTimestampMs).coerceAtLeast(0L)
                                } else 0L
                                deliverTranscript(context, generation, processedText, sttPreset, model, language, durationMs)
                            } else {
                                withContext(Dispatchers.Main) {
                                    if (sessionGeneration == generation) {
                                        _recordingState.value = RecordingState.IDLE
                                        currentListener = null
                                    }
                                }
                                if (sessionGeneration == generation) {
                                    _isAgentMode.value = false
                                }
                            }
                            endStreamingSession(context, generation)
                        }
                        is com.groq.voicetyper.streaming.StreamingTranscriptEvent.Error -> {
                            if (sessionGeneration == generation) {
                                withContext(Dispatchers.Main) {
                                    showError("Streaming error: ${event.message}")
                                }
                                endStreamingSession(context, generation)
                            }
                        }
                        com.groq.voicetyper.streaming.StreamingTranscriptEvent.Closed -> {
                            // The server closed the socket without a Final. If the
                            // session is still active, end it explicitly so the user
                            // can retry; previously the session hung in RECORDING with
                            // a dead socket, or in TRANSCRIBING forever.
                            if (_recordingState.value == RecordingState.RECORDING ||
                                _recordingState.value == RecordingState.TRANSCRIBING
                            ) {
                                // showError FIRST: endStreamingSession cancels this
                                // collect job, and any suspension point after that
                                // would throw CancellationException, silently killing
                                // the error surfacing (the hang S5c described).
                                withContext(Dispatchers.Main) {
                                    if (sessionGeneration == generation) {
                                        showError("Streaming connection closed before the transcript finished.")
                                    }
                                }
                                endStreamingSession(context, generation)
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Intentional session end (cancel/stop/watchdog/teardown). Never
                // surface a spurious "connection failed" error for an intentional stop.
                throw e
            } catch (e: Exception) {
                if (sessionGeneration == generation) {
                    withContext(Dispatchers.Main) {
                        showError("Streaming connection failed: ${e.localizedMessage}")
                    }
                    endStreamingSession(context, generation)
                }
            }
        }
    }

    /**
     * Single authoritative teardown for the streaming session. Idempotent; safe to
     * call from every streaming exit (Final, Error, Closed, missing API key, cancel,
     * mic-start failure, watchdog, destroy) and from inside the collect job itself
     * (the job is cancelled, and the statements after this call in the job body are
     * plain state writes with no suspension points).
     *
     * Every exit path to IDLE must converge here so that:
     * - the AudioRecord is always stopped (never two captures on the next tap),
     * - the WebSocket is closed and the writer job cancelled,
     * - stale async callbacks cannot touch the next session's listener/state.
     */
    private fun endStreamingSession(context: Context, generation: Long) {
        streamingAudioCapture?.stopCapture()
        streamingAudioCapture = null
        streamingTranscriber?.close()
        streamingTranscriber = null
        streamingCollectJob?.cancel()
        streamingCollectJob = null
        activeStreaming = false
        if (sessionGeneration == generation) {
            currentListener = null
            sessionOwner = SessionOwner.BUBBLE
            recordingStartTimestampMs = 0L
            _partialText.value = ""
            // One-turn agent pick ends with the turn; never leak it into
            // the next session.
            activeAgentId = null
        }
        unregisterNoisyReceiver(context)
        unregisterMicPrivacyCallback(context)
    }

    private suspend fun failStreamingStart(context: Context, generation: Long) {
        withContext(Dispatchers.Main) {
            if (sessionGeneration == generation) {
                showError("Could not start streaming microphone. Check permissions and try again.")
            }
        }
        endStreamingSession(context, generation)
        _recordingState.value = RecordingState.IDLE
    }

    fun stopRecording(context: Context) {
        if (_recordingState.value != RecordingState.RECORDING) return
        _recordingState.value = RecordingState.TRANSCRIBING
        unregisterNoisyReceiver(context)
        unregisterMicPrivacyCallback(context)

        val durationMs = if (recordingStartTimestampMs > 0L) {
            (System.currentTimeMillis() - recordingStartTimestampMs).coerceAtLeast(0L)
        } else 0L

        amplitudeCollectJob?.cancel()
        amplitudeCollectJob = null
        if (activeStreaming) {
            val capture = streamingAudioCapture
            val transcriber = streamingTranscriber
            val generation = sessionGeneration
            scope.launch {
                capture?.stopCapture()
                transcriber?.stopAndFinalize()
                // Watchdog: if the provider never delivers a Final/Error/Closed (dead
                // socket, silent close), force teardown so the session cannot hang in
                // TRANSCRIBING forever (previously it did exactly that).
                delay(STREAMING_FINALIZE_TIMEOUT_MS)
                if (sessionGeneration == generation && _recordingState.value == RecordingState.TRANSCRIBING) {
                    withContext(Dispatchers.Main) {
                        showError("Streaming transcription did not complete. Please try again.")
                    }
                    endStreamingSession(context, generation)
                    _recordingState.value = RecordingState.IDLE
                }
            }
            return
        }

        // Batch and offline sessions have no async Final path — the session clock
        // stops now. For streaming, the timestamp stays live until the Final arrives
        // (the Final handler computes durationMs; endStreamingSession zeroes it).
        recordingStartTimestampMs = 0L

        if (activeOffline) {
            val generation = sessionGeneration
            engineStateCollectJob?.cancel()
            engineStateCollectJob = null
            modelErrorCollectJob?.cancel()
            modelErrorCollectJob = null
            _offlineEngineState.value = OfflineEngineState.UNLOADED

            scope.launch {
                if (sessionGeneration != generation) return@launch
                try {
                    val pipeline = OfflinePipelineProvider.getInstance(context, activeEngineType ?: OfflineEngineType.SENSEVOICE)
                    if (pipeline.isRunning.value) {
                        pipeline.stop()
                    } else {
                        pipeline.forceRelease()
                    }
                    val rawTranscription = offlineTextAccumulator.toString().trim()
                    if (rawTranscription.isNotEmpty()) {
                        val tidiedOffline = applyVoiceTextCleanup(context, rawTranscription, getEffectiveLanguage(context))
                        val dictedOffline = com.groq.voicetyper.dictionary.DictionaryTextPostProcessor.process(context, tidiedOffline)
                        // Offline stays offline: cleanup skips (identity), V1 rules still apply.
                        // Agent sessions bypass post-processing entirely (verbatim for the agent pipeline).
                        val finalTranscription = if (_isAgentMode.value) dictedOffline
                        else applyTranscriptionPostProcessing(context, dictedOffline, isOfflineActive = true)
                        val lang = getEffectiveLanguage(context)
                        val engineModelName = getModelName(activeEngineType ?: OfflineEngineType.SENSEVOICE)
                        scope.launch(Dispatchers.IO) {
                            if (sessionGeneration != generation) return@launch
                            HistoryRepository.save(context.applicationContext, finalTranscription, "offline", engineModelName, lang, durationMs, false)
                        }
        withContext(Dispatchers.Main) {
            if (sessionGeneration == generation) {
                currentListener?.onTranscription(finalTranscription)
            }
        }
                    }
                    if (sessionGeneration == generation) {
                        offlineTextAccumulator.setLength(0)
                        activeEngineType = null
                        _recordingState.value = RecordingState.IDLE
                        _isAgentMode.value = false
                        currentListener = null
                        activeAgentId = null
                    }
                } catch (e: Exception) {
                    if (sessionGeneration == generation) {
                        showError("Offline transcription failed: ${e.localizedMessage}")
                        activeEngineType = null
                        _isAgentMode.value = false
                        activeAgentId = null
                    }
                }
            }
        } else {
            // Session ownership: capture the generation on the synchronous stop
            // path, BEFORE any async hop. The in-flight upload belongs to this
            // session; a cancel plus a new session afterwards must not adopt it.
            val generation = sessionGeneration
            val file = audioRecorder?.stopRecording()
            if (file != null) {
                transcribeAudioOnline(context, file, durationMs, generation)
            } else {
                _recordingState.value = RecordingState.IDLE
                _isAgentMode.value = false
                currentListener = null
            }
        }
    }

    fun cancelRecording(context: Context, reason: CancelReason = CancelReason.USER_DISCARD) {
        if (sessionOwner != SessionOwner.BUBBLE) return
        cancelSessionInternal(context, reason)
    }

    internal fun cancelImeRecording(context: Context, reason: CancelReason = CancelReason.INCIDENTAL) {
        if (sessionOwner != SessionOwner.IME) return
        cancelSessionInternal(context, reason)
    }

    private fun cancelSessionInternal(context: Context, reason: CancelReason) {
        // Recorded before any teardown so an in-flight transcript delivery can
        // classify its own salvage decision when the listener is already gone.
        sessionDiscardReason = reason
        val generation = sessionGeneration
        recordingStartTimestampMs = 0L
        _recordingState.value = RecordingState.IDLE
        amplitudeCollectJob?.cancel()
        amplitudeCollectJob = null

        _isAgentMode.value = false
        activeAgentId = null
        _partialText.value = ""
        if (activeStreaming) {
            endStreamingSession(context, generation)
        } else if (activeOffline) {

            engineStateCollectJob?.cancel()
            engineStateCollectJob = null
            modelErrorCollectJob?.cancel()
            modelErrorCollectJob = null
            _offlineEngineState.value = OfflineEngineState.UNLOADED

            scope.launch {
                // A new session may have started while this teardown was queued;
                // never tear down the new session's pipeline.
                if (sessionGeneration != generation) return@launch
                try {
                    val pipeline = OfflinePipelineProvider.getInstance(context, activeEngineType ?: OfflineEngineType.SENSEVOICE)
                    pipeline.forceRelease()
                } catch (e: Exception) {
                    Log.w(TAG, "Error force releasing offline pipeline on cancel", e)
                } finally {
                    offlineTextAccumulator.setLength(0)
                    activeEngineType = null
                    currentListener = null
                }
            }
        } else {
            audioRecorder?.cancelRecording()
            currentListener = null
        }
        unregisterNoisyReceiver(context)
        unregisterMicPrivacyCallback(context)
    }

    private fun transcribeAudioOnline(context: Context, file: File, durationMs: Long, generation: Long) {
        val sttPreset = SecurityUtils.getSttPreset(context)
        val sttKey = SecurityUtils.getProviderApiKey(context, "stt", sttPreset)
        if (sttKey.isNullOrBlank()) {
            _isAgentMode.value = false
            activeAgentId = null
            showError("API Key is missing for STT provider: ${sttPreset.uppercase()}")
            file.delete()
            return
        }

        val llmPreset = SecurityUtils.getLlmPreset(context)
        val llmKey = SecurityUtils.getProviderApiKey(context, "llm", llmPreset)
        if (_isAgentMode.value && llmKey.isNullOrBlank()) {
            _isAgentMode.value = false
            activeAgentId = null
            showError("API Key is missing for Agent provider: ${llmPreset.uppercase()}")
            file.delete()
            return
        }

        scope.launch {
            val languageCode = getEffectiveLanguage(context)
            val sttBaseUrl = SecurityUtils.getSttBaseUrl(context, sttPreset)
            val sttModel = SecurityUtils.getSttModel(context, sttPreset)

            // Auto-detect: only send a language hint to the STT API when the user
            // explicitly chose one. Passing null makes Whisper detect the spoken
            // language itself instead of assuming the keyboard/device language.
            val sttLanguage = SecurityUtils.getSttLanguage(context).ifBlank { null }

            val result = GroqClient.transcribe(sttBaseUrl, sttModel, sttKey, file, sttLanguage)
            result.fold(
                onSuccess = { rawText ->
                    if (rawText.isNotBlank()) {
                        val tidiedOnline = applyVoiceTextCleanup(context, rawText, languageCode)
                        val dictedOnline = com.groq.voicetyper.dictionary.DictionaryTextPostProcessor.process(context, tidiedOnline)
                        // Online transcription: AI cleanup may run. Agent sessions
                        // bypass post-processing entirely (verbatim for the agent pipeline).
                        val text = if (_isAgentMode.value) dictedOnline
                        else applyTranscriptionPostProcessing(context, dictedOnline, isOfflineActive = false)
                        deliverTranscript(context, generation, text, sttPreset, sttModel, languageCode, durationMs)
                    } else {
                        if (sessionGeneration == generation) {
                            _recordingState.value = RecordingState.IDLE
                            currentListener = null
                            _isAgentMode.value = false
                            activeAgentId = null
                        }
                    }
                },
                onFailure = { error ->
                    if (sessionGeneration == generation) {
                        showError(error.localizedMessage ?: "Transcription failed")
                        _isAgentMode.value = false
                        activeAgentId = null
                    }
                }
            )
        }
    }

    /**
     * Delivers a completed transcript through the session's listener exactly once,
     * routing through the Agent command pipeline when Agent Mode is on. Shared by the
     * batch path ([transcribeAudioOnline]) and the streaming Final path so Agent Mode
     * behaves identically in both transcription modes. Generation-guarded on every
     * async hop; a newer session can never receive a stale transcript.
     *
     * The generation arrives from the caller (captured synchronously at record-stop
     * for batch, at stream-start for streaming). Delivery never re-reads the current
     * [sessionGeneration] to identify which session a transcript belongs to - a
     * re-read would let a flight that outlived its session deliver into, or save
     * into, the session that replaced it.
     */
    private suspend fun deliverTranscript(
        context: Context,
        generation: Long,
        text: String,
        sttPreset: String,
        model: String,
        language: String,
        durationMs: Long
    ) {
        val isAgent = _isAgentMode.value
        val listener = currentListener ?: run {
            // The listener was removed while the transcript was in flight
            // (incidental teardown: service stop, IME destroy, audio reroute).
            // The completed transcript belongs to the user: salvage it into
            // history unless the session was explicitly discarded (X) or
            // privacy-suppressed. Both the generation comparison and the reason
            // read happen synchronously here, before the save is launched, so
            // a teardown racing between check and save cannot reclassify it.
            val discardReason = sessionDiscardReason
            val salvage = sessionGeneration == generation &&
                (discardReason == null || discardReason == CancelReason.INCIDENTAL)
            if (salvage) {
                scope.launch(Dispatchers.IO) {
                    if (sessionGeneration != generation) return@launch
                    HistoryRepository.save(context.applicationContext, text, sttPreset, model, language, durationMs, isAgent)
                }
            }
            completeWithoutExternalDelivery(generation)
            return
        }

        scope.launch(Dispatchers.IO) {
            if (sessionGeneration != generation) return@launch
            HistoryRepository.save(context.applicationContext, text, sttPreset, model, language, durationMs, isAgent)
        }

        if (isAgent) {
            val contextText = listener.getContextText()
            val llmPreset = SecurityUtils.getLlmPreset(context)
            val llmKey = SecurityUtils.getProviderApiKey(context, "llm", llmPreset)
            if (llmKey.isNullOrBlank()) {
                if (sessionGeneration == generation) {
                    _isAgentMode.value = false
                    activeAgentId = null
                }
                showError("API Key is missing for Agent provider: ${llmPreset.uppercase()}")
                return
            }
            val llmBaseUrl = SecurityUtils.getLlmBaseUrl(context, llmPreset)
            val llmModel = SecurityUtils.getLlmModel(context, llmPreset)

            // Active custom agent resolves here at deliver time, so a switch
            // made mid-recording still applies. Anything unset or unknown
            // falls back to the built-in prompt, preserving current behavior.
            val agentPrompt = try {
                val agent = com.groq.voicetyper.agent.AgentPreferences.resolveActiveAgent(
                    context,
                    activeAgentId
                )
                if (agent.isBuiltIn || agent.hint.isNullOrBlank()) {
                    CommandProcessor.BUILT_IN_SYSTEM_PROMPT
                } else {
                    CommandProcessor.buildAgentSystemPrompt(agent.hint)
                }
            } catch (_: Exception) {
                CommandProcessor.BUILT_IN_SYSTEM_PROMPT
            }

            val cmdResult = CommandProcessor.processCommand(llmBaseUrl, llmModel, llmKey, text, contextText, agentPrompt)
            cmdResult.fold(
                onSuccess = { commandResult ->
                    withContext(Dispatchers.Main) {
                        if (sessionGeneration == generation) {
                            listener.onCommand(commandResult, contextText)
                            _recordingState.value = RecordingState.IDLE
                            currentListener = null
                        }
                    }
                },
                onFailure = { error ->
                    if (sessionGeneration == generation) {
                        showError(error.localizedMessage ?: "Agent processing failed")
                    }
                }
            )
        } else {
            withContext(Dispatchers.Main) {
                if (sessionGeneration == generation) {
                    listener.onTranscription(text)
                    _recordingState.value = RecordingState.IDLE
                    currentListener = null
                }
            }
        }
        if (sessionGeneration == generation) {
            _isAgentMode.value = false
            activeAgentId = null
        }
    }

    private fun completeWithoutExternalDelivery(generation: Long) {
        if (sessionGeneration != generation) return
        _recordingState.value = RecordingState.IDLE
        currentListener = null
        _isAgentMode.value = false
        activeAgentId = null
        // The salvage decision for this generation has been committed; clear so
        // the field never carries a stale cause into a future session.
        sessionDiscardReason = null
    }

    private fun getEffectiveLanguage(context: Context): String {
        val saved = SecurityUtils.getSttLanguage(context)
        return if (saved.isNotBlank()) saved else getKeyboardLanguageCode(context)
    }

    private fun getKeyboardLanguageCode(context: Context): String {
        return try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            val subtype = imm?.currentInputMethodSubtype
            val tag = subtype?.languageTag
            if (!tag.isNullOrBlank()) {
                val lang = tag.split("-")[0].lowercase()
                if (lang.length == 2) lang else "en"
            } else {
                val localeLang = java.util.Locale.getDefault().language
                if (!localeLang.isNullOrBlank() && localeLang.length == 2) localeLang else "en"
            }
        } catch (e: Exception) {
            "en"
        }
    }

    private fun showError(message: String) {
        _errorMessage.value = message
        _recordingState.value = RecordingState.ERROR
        currentListener?.onError(message)
        appContext?.let {
            unregisterNoisyReceiver(it)
            unregisterMicPrivacyCallback(it)
        }
        Log.e(TAG, "Operation failed.")

        // Auto-clear error state back to IDLE after 4 seconds
        handler.removeCallbacks(errorResetRunnable)
        handler.postDelayed(errorResetRunnable, 4000)
    }

    fun onTrimMemory(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || 
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            if (_recordingState.value == RecordingState.RECORDING || _recordingState.value == RecordingState.TRANSCRIBING) {
                Log.d(TAG, "onTrimMemory: Skipping offline pipeline release while a session is active.")
                return
            }
            Log.d(TAG, "onTrimMemory: Releasing offline pipeline resources to reclaim RAM.")
            val generation = sessionGeneration
            scope.launch {
                cancelPreWarm()
                if (sessionGeneration != generation) return@launch
                OfflinePipelineProvider.releaseInstance()
                com.groq.voicetyper.offline.v2.MoonshineV2ResidentManager.releaseAll()
            }
        }
    }

    fun destroy() {
        if (sessionOwner != SessionOwner.IME) return
        // IME teardown is system-driven churn, not a user discard: mark the
        // cause before nulling the listener so an in-flight transcript can
        // salvage itself at delivery.
        sessionDiscardReason = CancelReason.INCIDENTAL

        handler.removeCallbacks(errorResetRunnable)
        cancelPreWarm()
        amplitudeCollectJob?.cancel()
        amplitudeCollectJob = null
        engineStateCollectJob?.cancel()
        engineStateCollectJob = null
        modelErrorCollectJob?.cancel()
        modelErrorCollectJob = null
        currentListener = null

        audioRecorder?.cancelRecording()
        val ctxForTeardown = appContext
        if (ctxForTeardown != null) {
            endStreamingSession(ctxForTeardown, sessionGeneration)
        }

        // Reset all state flows so the next IME session starts clean.
        // This is critical: if the IME is destroyed mid-recording (e.g. keyboard switch),
        // these flows would otherwise carry stale state into the next session.
        _recordingState.value = RecordingState.IDLE
        _isAgentMode.value = false
        _errorMessage.value = null
        _offlineEngineState.value = OfflineEngineState.UNLOADED
        _amplitude.value = 0f
        _partialText.value = ""

        activeOffline = false
        activeEngineType = null
        offlineTextAccumulator.setLength(0)
        sessionOwner = SessionOwner.BUBBLE
        activeAgentId = null

        val ctx = appContext
        if (ctx != null) {
            unregisterNoisyReceiver(ctx)
            unregisterMicPrivacyCallback(ctx)
        }

        // Release the offline pipeline synchronously on a background thread.
        // We CANNOT use scope.launch here because the caller (onDestroy) will cancel
        // the scope immediately after this call, preventing the coroutine from running.
        // Using a fire-and-forget thread ensures cleanup actually completes.
        Thread {
            try {
                // runBlocking on this background thread ensures release() is awaited
                kotlinx.coroutines.runBlocking {
                    OfflinePipelineProvider.releaseInstance()
                    com.groq.voicetyper.offline.v2.MoonshineV2ResidentManager.releaseAll()
                }
            } catch (e: Exception) {
                Log.w(TAG, "destroy: Error releasing offline pipeline", e)
            }
        }.apply {
            isDaemon = true
            name = "ime-cleanup"
            start()
        }
    }

    private fun registerNoisyReceiver(context: Context) {
        if (noisyReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
                val appCtx = appContext ?: return
                val generation = sessionGeneration
                handler.post {
                    if (sessionGeneration != generation) return@post
                    if (_recordingState.value == RecordingState.RECORDING || _recordingState.value == RecordingState.TRANSCRIBING) {
                        cancelSessionInternal(appCtx, CancelReason.INCIDENTAL)
                    }
                }
            }
        }
        try {
            ContextCompat.registerReceiver(
                context.applicationContext,
                receiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyReceiver = receiver
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register audio becoming noisy receiver", e)
        }
    }

    private fun unregisterNoisyReceiver(context: Context) {
        val receiver = noisyReceiver ?: return
        noisyReceiver = null
        try {
            context.applicationContext.unregisterReceiver(receiver)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unregister audio becoming noisy receiver", e)
        }
    }

    private fun applyVoiceTextCleanup(
        context: Context,
        rawText: String,
        languageTag: String
    ): String {
        if (_isAgentMode.value) return rawText
        val spokenPunct = com.groq.voicetyper.voice.VoicePunctuationPreferences
            .isSpokenPunctuationEnabled(context)
        val punctuated = com.groq.voicetyper.voice.VoicePunctuationProcessor.process(
            rawText,
            enabled = spokenPunct,
            languageTag = languageTag
        )
        return com.groq.voicetyper.voice.VoiceTextNormalizer.normalize(punctuated)
    }

    private fun registerMicPrivacyCallback(context: Context) {
        if (micPrivacyWatcher != null) return
        val appCtx = context.applicationContext
        val generation = sessionGeneration
        val watcher = com.groq.voicetyper.audio.MicPrivacyWatcher(
            context = appCtx,
            handler = handler
        ) {
            if (sessionGeneration != generation) return@MicPrivacyWatcher
            if (_recordingState.value != RecordingState.RECORDING) return@MicPrivacyWatcher
            if (activeOffline && _offlineEngineState.value != OfflineEngineState.READY) return@MicPrivacyWatcher
            val nowMs = System.currentTimeMillis()
            val audibleRecently = lastAudibleFrameMs > 0L &&
                (nowMs - lastAudibleFrameMs) < com.groq.voicetyper.audio.MicPrivacyWatcher.CONFIRM_MS
            if (audibleRecently) return@MicPrivacyWatcher

            val listener = currentListener
            cancelSessionInternal(appCtx, CancelReason.INCIDENTAL)
            // Null synchronously before showError so listener.onError is never invoked twice.
            currentListener = null
            showError("Microphone is muted by system privacy switch")
            listener?.onError("Microphone is muted by system privacy switch")
        }
        micPrivacyWatcher = watcher
        watcher.start()
    }

    private fun unregisterMicPrivacyCallback(context: Context) {
        micPrivacyWatcher?.stop()
        micPrivacyWatcher = null
    }
}
