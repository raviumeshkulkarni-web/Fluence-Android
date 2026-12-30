package com.groq.voicetyper

import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import com.groq.voicetyper.autolearn.domain.AutoLearnSessionManager
import com.groq.voicetyper.autolearn.domain.AutoLearnFieldSnapshot
import com.groq.voicetyper.ime.EditorInfoHelper
import com.groq.voicetyper.ime.FieldStallGuard
import com.groq.voicetyper.ime.ImeInputConnectionHelper
import com.groq.voicetyper.ime.KeyboardPanelMode
import com.groq.voicetyper.ime.ui.StableMeasureFrame
import com.groq.voicetyper.offline.ModelAssetManager
import com.groq.voicetyper.offline.OfflineEngineType
import com.groq.voicetyper.offline.OfflinePreferences

class VoiceInputIME : InputMethodService(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry by lazy { LifecycleRegistry(this) }
    private val store by lazy { ViewModelStore() }
    private val savedStateRegistryController by lazy { SavedStateRegistryController.create(this) }

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val viewModelStore: ViewModelStore
        get() = store

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private lateinit var scope: CoroutineScope
    private lateinit var composeView: ComposeView

    private var isOfflineMode by mutableStateOf(false)
    private var isTargetExcluded by mutableStateOf(true)

    @Volatile
    private var currentTargetPackage: String? = null

    /** Masked input-type variation for app-aware formatting. Null when unknown. */
    @Volatile
    private var currentInputVariation: Int? = null

    // IME State (delegated to TranscriptionSessionManager)
    private var apiKey by mutableStateOf<String?>(null)
    private var recordingState by mutableStateOf(RecordingState.IDLE)
    private var isAgentMode by mutableStateOf(false)
    private var errorMessage by mutableStateOf<String?>(null)

    // Keyboard panel and privacy gating state
    private var currentPanelMode by mutableStateOf(KeyboardPanelMode.MAIN)
    private var isVoiceGated by mutableStateOf(false)
    private var activeCardBounds: android.graphics.Rect? = null

    private var stallGuard: FieldStallGuard? = null
    private var guardedFor: InputConnection? = null
    private var guardedConnection: InputConnection? = null
    private var stableMeasureFrame: StableMeasureFrame? = null

    override fun getCurrentInputConnection(): InputConnection? {
        val raw = super.getCurrentInputConnection() ?: return null
        if (guardedFor !== raw) {
            guardedFor = raw
            guardedConnection = FieldStallGuard(raw).also { stallGuard = it }
        }
        return guardedConnection
    }

    internal fun getGuardedInputConnection(): InputConnection? = currentInputConnection

    private val inputConnectionHelper = ImeInputConnectionHelper { getGuardedInputConnection() }

    private fun updateCardBounds(rect: android.graphics.Rect) {
        if (activeCardBounds != rect) {
            activeCardBounds = rect
            if (::composeView.isInitialized) {
                composeView.post {
                    composeView.requestLayout()
                }
            }
        }
    }

    // Backspace Swipe-to-Delete state
    private var initialCursorPos = -1
    private var swipeSelectLength = 0
    private var swipeTextBefore = ""

    private fun getCharsForWords(text: String, wordCount: Int): Int {
        if (text.isEmpty() || wordCount <= 0) return 0
        var count = 0
        var wordsFound = 0
        var i = text.length - 1
        
        while (i >= 0 && text[i].isWhitespace()) {
            count++
            i--
        }
        
        while (i >= 0 && wordsFound < wordCount) {
            while (i >= 0 && !text[i].isWhitespace()) {
                count++
                i--
            }
            wordsFound++
            while (i >= 0 && text[i].isWhitespace()) {
                count++
                i--
            }
        }
        return count
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate: Initializing VoiceInputIME service")
        savedStateRegistryController.performAttach()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

        // Collect state from the centralized manager to update Compose states
        scope.launch {
            TranscriptionSessionManager.recordingState.collect {
                recordingState = it
                updateScreenOnFlag(it == RecordingState.RECORDING)
            }
        }
        scope.launch {
            TranscriptionSessionManager.isAgentMode.collect {
                isAgentMode = it
            }
        }
        scope.launch {
            TranscriptionSessionManager.errorMessage.collect {
                errorMessage = it
            }
        }
    }

    override fun onCreateInputView(): View {
        Log.d(TAG, "onCreateInputView: Creating Compose input view")
        composeView = ComposeView(this).apply {
            setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
            )
        }

        // Set the window background to transparent so the app behind is visible around the floating pill
        window?.window?.let { win ->
            win.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                win.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                win.navigationBarColor = android.graphics.Color.TRANSPARENT
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                win.isNavigationBarContrastEnforced = false
            }
        }

        // Set lifecycle and VM store owners on the Window DecorView for correct tree resolution
        window?.window?.decorView?.let { decorView ->
            decorView.setViewTreeLifecycleOwner(this)
            decorView.setViewTreeViewModelStoreOwner(this)
            decorView.setViewTreeSavedStateRegistryOwner(this)
        }

        // Set owners on the Compose View as well to be absolutely safe
        composeView.setViewTreeLifecycleOwner(this)
        composeView.setViewTreeViewModelStoreOwner(this)
        composeView.setViewTreeSavedStateRegistryOwner(this)

        composeView.setContent {
            IMEScreen(
                audioRecorder = AudioRecorder(this), // Pass a dummy unused instance
                apiKey = apiKey,
                onBackspace = {
                    if (!isCurrentTargetAllowed()) return@IMEScreen
                    val conn = getGuardedInputConnection()
                    if (conn != null) {
                        if (!isCurrentTargetAllowed()) return@IMEScreen
                        val selectedText = conn.getSelectedText(0)
                        if (!selectedText.isNullOrEmpty()) {
                            if (!isCurrentTargetAllowed()) return@IMEScreen
                            conn.commitText("", 1)
                        } else {
                            if (!isCurrentTargetAllowed()) return@IMEScreen
                            conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                            if (!isCurrentTargetAllowed()) return@IMEScreen
                            conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                        }
                    }
                },
                onBackspaceSelect = { words ->
                    if (!isCurrentTargetAllowed()) return@IMEScreen
                    val conn = getGuardedInputConnection() ?: return@IMEScreen
                    if (initialCursorPos == -1) {
                        if (!isCurrentTargetAllowed()) return@IMEScreen
                        val extracted = conn.getExtractedText(ExtractedTextRequest(), 0)
                        initialCursorPos = extracted?.selectionStart ?: -1
                        if (!isCurrentTargetAllowed()) return@IMEScreen
                        swipeTextBefore = conn.getTextBeforeCursor(300, 0)?.toString() ?: ""
                    }
                    val lengthToSelect = getCharsForWords(swipeTextBefore, words)
                    swipeSelectLength = lengthToSelect
                    if (initialCursorPos != -1 && lengthToSelect > 0) {
                        val start = (initialCursorPos - lengthToSelect).coerceAtLeast(0)
                        if (!isCurrentTargetAllowed()) return@IMEScreen
                        conn.setSelection(start, initialCursorPos)
                    }
                },
                onBackspaceDeleteSelected = {
                    if (!isCurrentTargetAllowed()) return@IMEScreen
                    val conn = getGuardedInputConnection()
                    if (conn != null && swipeSelectLength > 0) {
                        if (!isCurrentTargetAllowed()) return@IMEScreen
                        conn.commitText("", 1)
                    }
                    initialCursorPos = -1
                    swipeSelectLength = 0
                    swipeTextBefore = ""
                },
                onBackspaceCancelSelect = {
                    if (!isCurrentTargetAllowed()) return@IMEScreen
                    val conn = getGuardedInputConnection()
                    if (conn != null && initialCursorPos != -1) {
                        if (!isCurrentTargetAllowed()) return@IMEScreen
                        conn.setSelection(initialCursorPos, initialCursorPos)
                    }
                    initialCursorPos = -1
                    swipeSelectLength = 0
                    swipeTextBefore = ""
                },
                recordingState = recordingState,
                isAgentMode = isAgentMode,
                isTargetExcluded = isTargetExcluded,
                isVoiceGated = isVoiceGated,
                editorInfo = currentInputEditorInfo,
                panelMode = currentPanelMode,
                onPanelModeChange = { mode ->
                    currentPanelMode = mode
                    composeView.post { composeView.requestLayout() }
                },
                onCommitPunctuation = { sym ->
                    if (isCurrentTargetAllowed()) {
                        inputConnectionHelper.commitPunctuation(sym)
                    }
                },
                onCommitText = { text ->
                    if (isCurrentTargetAllowed()) {
                        inputConnectionHelper.commitTextSafely(text)
                    }
                },
                onCommitSpace = {
                    if (isCurrentTargetAllowed()) {
                        inputConnectionHelper.commitSpace(currentInputEditorInfo)
                    }
                },
                onPerformAction = {
                    if (isCurrentTargetAllowed()) {
                        inputConnectionHelper.performAction(currentInputEditorInfo)
                    }
                },
                onHideKeyboard = {
                    requestHideSelf(0)
                },
                onMoveCursor = { direction ->
                    if (isCurrentTargetAllowed()) {
                        inputConnectionHelper.moveCursor(direction)
                    }
                },
                onBoundsChanged = { rect ->
                    updateCardBounds(rect)
                },
                errorMessage = errorMessage,
                onCancelRecording = {
                    TranscriptionSessionManager.cancelImeRecording(
                        this@VoiceInputIME,
                        CancelReason.USER_DISCARD
                    )
                },
                onStartRecording = { agentMode ->
                    if (isVoiceGated) {
                        Log.d(TAG, "Voice recording blocked: field is gated for privacy/safety")
                        return@IMEScreen
                    }
                    if (isCurrentTargetAllowed()) {
                        val isOffline = OfflinePreferences.isOfflineModeEnabled(this@VoiceInputIME)
                        val targetPackage = currentTargetPackage
                        TranscriptionSessionManager.startImeRecording(
                            context = this@VoiceInputIME,
                            isOffline = isOffline,
                            agentMode = agentMode,
                            targetPackage = targetPackage,
                            inputTypeVariation = currentInputVariation,
                            listener = object : SessionListener {
                                override fun onTranscription(text: String) {
                                    val connection = if (isCurrentTargetAllowed() && !isVoiceGated) {
                                        getGuardedInputConnection()
                                    } else {
                                        null
                                    }
                                    val delivered = connection != null && try {
                                        val before = connection.getTextBeforeCursor(100, 0)?.toString()
                                        val after = connection.getTextAfterCursor(100, 0)?.toString()
                                        val plan = com.groq.voicetyper.voice.VoiceSpacing.calculateInsertion(
                                            textBefore = before,
                                            textToInsert = text,
                                            textAfter = after
                                        )
                                        var commitSucceeded = false
                                        connection.beginBatchEdit()
                                        try {
                                            val deletionSucceeded = plan.deleteBefore == 0 ||
                                                connection.deleteSurroundingText(plan.deleteBefore, 0)
                                            if (deletionSucceeded) {
                                                commitSucceeded = connection.commitText(plan.formattedText, 1)
                                            }
                                        } finally {
                                            connection.endBatchEdit()
                                        }
                                        commitSucceeded
                                    } catch (e: Exception) {
                                        Log.w(TAG, "Failed to commit transcript to input connection", e)
                                        false
                                    }
                                    if (delivered) {
                                        if (isCurrentTargetAllowed() && !isVoiceGated) {
                                            AutoLearnSessionManager.startSession(text, this@VoiceInputIME)
                                        }
                                    } else {
                                        rescueTranscriptToClipboard(this@VoiceInputIME, text)
                                    }
                                }

                                override fun onCommand(command: CommandResult, contextText: String) {
                                    if (isCurrentTargetAllowed() && !isVoiceGated) {
                                        executeCommandAction(command, contextText)
                                    }
                                }

                                override fun getContextText(): String {
                                    if (!isCurrentTargetAllowed() || isVoiceGated) return ""
                                    return getGuardedInputConnection()?.getTextBeforeCursor(5000, 0)?.toString() ?: ""
                                }

                                override fun onError(message: String) {
                                    // State handled by manager
                                }
                            }
                        )
                    }
                },
                onStopRecording = {
                    TranscriptionSessionManager.stopRecording(this@VoiceInputIME)
                },
                onSwitchKeyboard = {
                    try {
                        var switched = false
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                            switched = this@VoiceInputIME.switchToNextInputMethod(false)
                        } else {
                            val token = this@VoiceInputIME.window?.window?.attributes?.token
                            if (token != null) {
                                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                                switched = imm.switchToNextInputMethod(token, false)
                            }
                        }
                        if (!switched) {
                            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                            imm.showInputMethodPicker()
                        }
                    } catch (e: Throwable) {
                        android.util.Log.e("VoiceInputIME", "Failed to switch keyboard", e)
                    }
                },
                isOfflineReady = isOfflineModelReady(),
                isOfflineMode = isOfflineMode
            )
        }
        val frame = StableMeasureFrame(this).apply {
            addView(
                composeView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        stableMeasureFrame = frame
        return frame
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onComputeInsets(outInsets: Insets?) {
        super.onComputeInsets(outInsets)
        if (outInsets == null) return
        // Guard: composeView must be initialized AND laid out (height > 0).
        if (!::composeView.isInitialized) return
        val view = composeView
        val windowHeight = view.height
        if (windowHeight <= 0) return

        val density = resources.displayMetrics.density
        val bounds = activeCardBounds

        val rect = if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            val pad = (4 * density).toInt()
            android.graphics.Rect(
                0,
                (bounds.top - pad).coerceAtLeast(0),
                view.width,
                windowHeight
            )
        } else {
            val cardHeight = when (currentPanelMode) {
                KeyboardPanelMode.MAIN -> (170 * density).toInt()
                KeyboardPanelMode.PUNCTUATION, KeyboardPanelMode.NUMBERS -> (250 * density).toInt()
            }
            val top = (windowHeight - cardHeight).coerceAtLeast(0)
            android.graphics.Rect(0, top, view.width, windowHeight)
        }

        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(rect)
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        stallGuard?.noteResponsive()
        inputConnectionHelper.resetSpaceSequence()
        currentTargetPackage = info?.packageName?.toString()
        currentInputVariation = info?.inputType
            ?.takeIf { it != InputType.TYPE_NULL }
            ?.let { it and InputType.TYPE_MASK_VARIATION }
        isTargetExcluded = PrivacyPreferences.isPackageExcluded(this, currentTargetPackage)
        val isSafe = EditorInfoHelper.isFieldSafeForVoice(info)
        isVoiceGated = !isSafe || isTargetExcluded
        // Fail-closed: focus moved to a sensitive field mid-recording (same package,
        // view not finished) — cancel the in-flight voice session so nothing commits there.
        if (!isSafe && (recordingState == RecordingState.RECORDING || recordingState == RecordingState.TRANSCRIBING)) {
            TranscriptionSessionManager.cancelImeRecording(this, CancelReason.PRIVACY_GUARD)
        } else if (isTargetExcluded && recordingState == RecordingState.RECORDING) {
            // Stop the mic immediately on entering an excluded app so nothing
            // spoken there is captured, while finalizing prior speech to
            // History + clipboard rescue (zero data loss, zero writes to excluded app).
            TranscriptionSessionManager.stopRecording(this)
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        Log.d(TAG, "onStartInputView: Starting input view, restarting=$restarting, inputType=${info?.inputType}")
        currentTargetPackage = info?.packageName?.toString()
        currentInputVariation = info?.inputType
            ?.takeIf { it != InputType.TYPE_NULL }
            ?.let { it and InputType.TYPE_MASK_VARIATION }
        isTargetExcluded = PrivacyPreferences.isPackageExcluded(this, currentTargetPackage)
        apiKey = SecurityUtils.getProviderApiKey(this, "stt", SecurityUtils.getSttPreset(this))
        isOfflineMode = OfflinePreferences.isOfflineModeEnabled(this)

        val isSafe = EditorInfoHelper.isFieldSafeForVoice(info)
        isVoiceGated = !isSafe || isTargetExcluded

        // Fail-closed: same guard as onStartInput for the view lifecycle path.
        if (!isSafe && (recordingState == RecordingState.RECORDING || recordingState == RecordingState.TRANSCRIBING)) {
            TranscriptionSessionManager.cancelImeRecording(this, CancelReason.PRIVACY_GUARD)
        } else if (isTargetExcluded && recordingState == RecordingState.RECORDING) {
            // Stop the mic immediately on entering an excluded app so nothing
            // spoken there is captured, while finalizing prior speech to
            // History + clipboard rescue (zero data loss, zero writes to excluded app).
            TranscriptionSessionManager.stopRecording(this)
        }

        if (!restarting) {
            currentPanelMode = if (EditorInfoHelper.isNumericField(info)) {
                KeyboardPanelMode.NUMBERS
            } else {
                KeyboardPanelMode.MAIN
            }
        }

        AutoLearnSessionManager.onStartInput(info, this)
        if (!isTargetExcluded && isSafe) {
            TranscriptionSessionManager.preWarmOfflinePipeline(this)
        }

        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    override fun onWindowShown() {
        super.onWindowShown()
        stableMeasureFrame?.onShownAgain()
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        stallGuard?.noteResponsive()
        if (!isCurrentTargetAllowed()) {
            AutoLearnSessionManager.endSession()
            return
        }
        val conn = getGuardedInputConnection() ?: return
        val textBefore = conn.getTextBeforeCursor(1000, 0)?.toString() ?: ""
        val textAfter = conn.getTextAfterCursor(1000, 0)?.toString() ?: ""
        val surroundingText = textBefore + textAfter
        AutoLearnSessionManager.onTextUpdated(
            surroundingText,
            this,
            AutoLearnFieldSnapshot.fromEditorInfo(currentInputEditorInfo)
        )
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        inputConnectionHelper.resetSpaceSequence()
        AutoLearnSessionManager.endSession()
        TranscriptionSessionManager.cancelPreWarm()

        currentPanelMode = KeyboardPanelMode.MAIN
        activeCardBounds = null
        isVoiceGated = true

        // Windows parity: keyboard dismissal or input-method switching must
        // NOT cancel an in-flight session. The session is process-scoped and
        // survives the collapsed IME; a genuine IME teardown still cancels in
        // onDestroy. Delivery handles the absent input connection by falling
        // back to history persistence.
        currentTargetPackage = null
        currentInputVariation = null
        isTargetExcluded = true

        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        TranscriptionSessionManager.onTrimMemory(level)
    }

    override fun onDestroy() {
        // Cancel any active recording FIRST, before we destroy anything.
        // This ensures the SessionManager's state is clean before we reset it.
        if (recordingState == RecordingState.RECORDING || recordingState == RecordingState.TRANSCRIBING) {
            TranscriptionSessionManager.cancelImeRecording(this, CancelReason.INCIDENTAL)
        }

        // Destroy the session manager state (resets all StateFlows, releases pipeline).
        TranscriptionSessionManager.destroy()

        // Explicitly clear ViewTree owners from the decor view to prevent leaking
        // references to the destroyed service instance when switching keyboards.
        window?.window?.decorView?.let { decorView ->
            decorView.setViewTreeLifecycleOwner(null)
            decorView.setViewTreeViewModelStoreOwner(null)
            decorView.setViewTreeSavedStateRegistryOwner(null)
        }

        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        // Cancel the IME's own coroutine scope (the state collectors launched in onCreate).
        // This is safe to cancel because TranscriptionSessionManager has its own process-level scope.
        scope.cancel()
        super.onDestroy()
        guardedFor = null
        guardedConnection = null
        stallGuard = null
        stableMeasureFrame = null
    }

    private fun executeCommandAction(result: CommandResult, contextText: String) {
        if (!isCurrentTargetAllowed() || isVoiceGated) return
        val conn = getGuardedInputConnection() ?: return
        Log.d(TAG, "Executing IME command action: ${result.action}")
        when (result.action) {
            "DELETE_CHARS" -> {
                if (result.deleteCount > 0) {
                    if (!isCurrentTargetAllowed()) return
                    conn.deleteSurroundingText(result.deleteCount, 0)
                }
            }
            "REPLACE_TEXT" -> {
                val charsToDelete = contextText.length
                if (charsToDelete > 0) {
                    if (!isCurrentTargetAllowed()) return
                    conn.deleteSurroundingText(charsToDelete, 0)
                }
                if (!isCurrentTargetAllowed()) return
                conn.commitText(result.replacementText ?: "", 1)
            }
            "INSERT_TEXT" -> {
                if (!isCurrentTargetAllowed()) return
                conn.commitText(result.insertionText ?: "", 1)
            }
            "SELECT_ALL" -> {
                if (!isCurrentTargetAllowed()) return
                conn.performContextMenuAction(android.R.id.selectAll)
            }
            "MOVE_CURSOR" -> {
                if (!isCurrentTargetAllowed()) return
                val textBefore = conn.getTextBeforeCursor(10000, 0)?.length ?: 0
                if (!isCurrentTargetAllowed()) return
                val textAfter = conn.getTextAfterCursor(10000, 0)?.length ?: 0
                val totalLength = textBefore + textAfter
                val targetPos = if (result.cursorPosition?.equals("START", ignoreCase = true) == true) 0 else totalLength
                if (!isCurrentTargetAllowed()) return
                conn.setSelection(targetPos, targetPos)
            }
            "SEND" -> {
                val editorInfo = currentInputEditorInfo
                if (editorInfo != null && editorInfo.actionId != 0) {
                    if (!isCurrentTargetAllowed()) return
                    conn.performEditorAction(editorInfo.actionId)
                } else {
                    if (!isCurrentTargetAllowed()) return
                    conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                    if (!isCurrentTargetAllowed()) return
                    conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                }
            }
        }
    }

    private fun isCurrentTargetAllowed(): Boolean {
        // Fail-closed (review must-fix): an unknown or blank target package
        // can be neither verified against privacy exclusions nor trusted;
        // no recording, delivery, command or auto-learn handling proceeds.
        val pkg = currentTargetPackage
        return !pkg.isNullOrBlank() && !PrivacyPreferences.isPackageExcluded(this, pkg)
    }

    private fun isOfflineModelReady(): Boolean {
        return when (OfflinePreferences.getEngineType(this)) {
            OfflineEngineType.SENSEVOICE -> ModelAssetManager.isModelReadySync(this)
            OfflineEngineType.TINYASR_EN_RU_UK ->
                com.groq.voicetyper.offline.tinyasr.TinyAsrModelManager.isModelReadySync(this)
            OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING ->
                com.groq.voicetyper.offline.v2.MoonshineV2ModelManager.isModelReadySync(
                    this, com.groq.voicetyper.offline.v2.MoonshineV2ModelType.SMALL)
            OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING ->
                com.groq.voicetyper.offline.v2.MoonshineV2ModelManager.isModelReadySync(
                    this, com.groq.voicetyper.offline.v2.MoonshineV2ModelType.MEDIUM)
        }
    }

    private fun updateScreenOnFlag(keepScreenOn: Boolean) {
        val w = window?.window ?: return
        if (keepScreenOn) {
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    companion object {
        private const val TAG = "VoiceInputIME"
    }
}
