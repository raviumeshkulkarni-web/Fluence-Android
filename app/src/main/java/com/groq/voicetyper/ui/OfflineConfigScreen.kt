package com.groq.voicetyper.ui

import com.groq.voicetyper.FeedbackBus
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.groq.voicetyper.offline.ModelAssetManager
import com.groq.voicetyper.offline.OfflineEngineType
import com.groq.voicetyper.offline.OfflinePreferences
import com.groq.voicetyper.offline.tinyasr.TinyAsrModelManager
import com.groq.voicetyper.offline.v2.MoonshineV2ModelManager
import com.groq.voicetyper.offline.v2.MoonshineV2ModelType
import com.groq.voicetyper.SettingsDivider
import com.groq.voicetyper.SettingsJointCard
import com.groq.voicetyper.SettingsSectionHeader
import com.groq.voicetyper.SettingsTopBar
import com.groq.voicetyper.pressScale
import com.groq.voicetyper.theme.FluenceShapes
import com.groq.voicetyper.theme.FluenceSpacing
import com.groq.voicetyper.theme.FluenceTypography
import com.groq.voicetyper.theme.PrecisionTheme
import kotlinx.coroutines.launch

@Composable
fun OfflineConfigScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = PrecisionTheme.colors
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var offlineEnabled by remember { mutableStateOf(false) }
    var selectedEngineType by remember { mutableStateOf(OfflineEngineType.TINYASR_EN_RU_UK) }

    // Multilingual (SenseVoice)
    var modelReady by remember { mutableStateOf(false) }
    var modelCorrupt by remember { mutableStateOf(false) }
    var modelVerifying by remember { mutableStateOf(true) }
    var modelSize by remember { mutableStateOf(0L) }
    val downloadProgress by ModelAssetManager.progress.collectAsState()

    // Fast (English) - v2 Small Streaming
    var v2SmallReady by remember { mutableStateOf(false) }
    var v2SmallCorrupt by remember { mutableStateOf(false) }
    var v2SmallVerifying by remember { mutableStateOf(true) }
    var v2SmallSize by remember { mutableStateOf(0L) }
    val v2SmallDownloadProgress by MoonshineV2ModelManager.getProgress(MoonshineV2ModelType.SMALL).collectAsState()

    // Pro (English) - v2 Medium Streaming
    var v2MediumReady by remember { mutableStateOf(false) }
    var v2MediumCorrupt by remember { mutableStateOf(false) }
    var v2MediumVerifying by remember { mutableStateOf(true) }
    var v2MediumSize by remember { mutableStateOf(0L) }
    val v2MediumDownloadProgress by MoonshineV2ModelManager.getProgress(MoonshineV2ModelType.MEDIUM).collectAsState()

    // Compact (Multilingual) - Telegram TinyASR en-ru-uk
    var tinyAsrReady by remember { mutableStateOf(false) }
    var tinyAsrCorrupt by remember { mutableStateOf(false) }
    var tinyAsrVerifying by remember { mutableStateOf(true) }
    var tinyAsrSize by remember { mutableStateOf(0L) }
    val tinyAsrDownloadProgress by TinyAsrModelManager.progress.collectAsState()

    LaunchedEffect(Unit) {
        offlineEnabled = OfflinePreferences.isOfflineModeEnabled(context)
        selectedEngineType = OfflinePreferences.getEngineType(context)

        modelSize = ModelAssetManager.getModelSizeOnDisk(context)
        v2SmallSize = MoonshineV2ModelManager.getModelSizeOnDisk(context, MoonshineV2ModelType.SMALL)
        v2MediumSize = MoonshineV2ModelManager.getModelSizeOnDisk(context, MoonshineV2ModelType.MEDIUM)

        modelVerifying = true
        modelReady = ModelAssetManager.isModelReady(context)
        modelCorrupt = !modelReady && ModelAssetManager.isModelReadySync(context)
        modelVerifying = false

        v2SmallVerifying = true
        v2SmallReady = MoonshineV2ModelManager.isModelReady(context, MoonshineV2ModelType.SMALL)
        v2SmallCorrupt = !v2SmallReady && MoonshineV2ModelManager.isModelReadySync(context, MoonshineV2ModelType.SMALL)
        v2SmallVerifying = false

        v2MediumVerifying = true
        v2MediumReady = MoonshineV2ModelManager.isModelReady(context, MoonshineV2ModelType.MEDIUM)
        v2MediumCorrupt = !v2MediumReady && MoonshineV2ModelManager.isModelReadySync(context, MoonshineV2ModelType.MEDIUM)
        v2MediumVerifying = false

        tinyAsrSize = TinyAsrModelManager.getModelSizeOnDisk(context)
        tinyAsrVerifying = true
        tinyAsrReady = TinyAsrModelManager.isModelReady(context)
        tinyAsrCorrupt = !tinyAsrReady && tinyAsrSize > 0L
        tinyAsrVerifying = false
    }

    LaunchedEffect(downloadProgress.state) {
        if (downloadProgress.state == ModelAssetManager.DownloadState.COMPLETED) {
            modelReady = true
            modelCorrupt = false
            modelSize = ModelAssetManager.getModelSizeOnDisk(context)
        } else if (downloadProgress.state == ModelAssetManager.DownloadState.IDLE) {
            modelReady = ModelAssetManager.isModelReadySync(context)
            modelSize = ModelAssetManager.getModelSizeOnDisk(context)
        }
    }

    LaunchedEffect(v2SmallDownloadProgress.state) {
        if (v2SmallDownloadProgress.state == MoonshineV2ModelManager.DownloadState.COMPLETED) {
            v2SmallReady = true
            v2SmallCorrupt = false
            v2SmallSize = MoonshineV2ModelManager.getModelSizeOnDisk(context, MoonshineV2ModelType.SMALL)
        } else if (v2SmallDownloadProgress.state == MoonshineV2ModelManager.DownloadState.IDLE) {
            v2SmallReady = MoonshineV2ModelManager.isModelReadySync(context, MoonshineV2ModelType.SMALL)
            v2SmallSize = MoonshineV2ModelManager.getModelSizeOnDisk(context, MoonshineV2ModelType.SMALL)
        }
    }

    LaunchedEffect(v2MediumDownloadProgress.state) {
        if (v2MediumDownloadProgress.state == MoonshineV2ModelManager.DownloadState.COMPLETED) {
            v2MediumReady = true
            v2MediumCorrupt = false
            v2MediumSize = MoonshineV2ModelManager.getModelSizeOnDisk(context, MoonshineV2ModelType.MEDIUM)
        } else if (v2MediumDownloadProgress.state == MoonshineV2ModelManager.DownloadState.IDLE) {
            v2MediumReady = MoonshineV2ModelManager.isModelReadySync(context, MoonshineV2ModelType.MEDIUM)
            v2MediumSize = MoonshineV2ModelManager.getModelSizeOnDisk(context, MoonshineV2ModelType.MEDIUM)
        }
    }

    LaunchedEffect(tinyAsrDownloadProgress.state) {
        if (tinyAsrDownloadProgress.state == TinyAsrModelManager.DownloadState.COMPLETED) {
            tinyAsrReady = true
            tinyAsrCorrupt = false
            tinyAsrSize = TinyAsrModelManager.getModelSizeOnDisk(context)
        } else if (tinyAsrDownloadProgress.state == TinyAsrModelManager.DownloadState.IDLE) {
            tinyAsrReady = TinyAsrModelManager.isModelReadySync(context)
            tinyAsrSize = TinyAsrModelManager.getModelSizeOnDisk(context)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = FluenceSpacing.Base)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsTopBar(title = "Offline Transcription", onBack = onNavigateBack)

                        // Section 1: Offline Dictation
            SettingsSectionHeader(
                title = "Offline Dictation",
                description = "On-device speech recognition without internet access"
            )
            SettingsJointCard {
                SettingsToggleRow(
                    title = "Offline Mode",
                    description = "Transcribe without internet.",
                    checked = offlineEnabled,
                    onCheckedChange = { checked ->
                        val selectedModelReady = when (selectedEngineType) {
                            OfflineEngineType.SENSEVOICE -> modelReady
                            OfflineEngineType.TINYASR_EN_RU_UK -> tinyAsrReady
                            OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING -> v2SmallReady
                            OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING -> v2MediumReady
                        }
                        if (checked && !selectedModelReady) {
                            FeedbackBus.show("Download the selected model first.")
                        } else {
                            offlineEnabled = checked
                            OfflinePreferences.setOfflineModeEnabled(context, checked)
                        }
                    }
                )
            }

            // Section 2: Recognition Model
            SettingsSectionHeader(
                title = "Recognition Model",
                description = "Pick the model architecture that fits your dictation speed and accuracy needs"
            )
            SettingsJointCard {
                ModelOptionCard(
                    title = "Everyday",
                    description = "Ultra-fast without compromising accuracy. Built for everyday English dictation.",
                    speedLevel = 5f,
                    accuracyLevel = 4.5f,
                    recommended = true,
                    isSelected = selectedEngineType == OfflineEngineType.TINYASR_EN_RU_UK,
                    onSelect = {
                        selectedEngineType = OfflineEngineType.TINYASR_EN_RU_UK
                        OfflinePreferences.setEngineType(context, OfflineEngineType.TINYASR_EN_RU_UK)
                    }
                )

                SettingsDivider()

                ModelOptionCard(
                    title = "Fast (English)",
                    description = "Quick, reliable English dictation for everyday use.",
                    speedLevel = 4f,
                    accuracyLevel = 4f,
                    recommended = false,
                    isSelected = selectedEngineType == OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING,
                    onSelect = {
                        selectedEngineType = OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING
                        OfflinePreferences.setEngineType(context, OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING)
                    }
                )

                SettingsDivider()

                ModelOptionCard(
                    title = "Fast (Multilingual)",
                    description = "Dictate in many languages with fast, on-device transcription.",
                    speedLevel = 5f,
                    accuracyLevel = 3f,
                    recommended = false,
                    isSelected = selectedEngineType == OfflineEngineType.SENSEVOICE,
                    onSelect = {
                        selectedEngineType = OfflineEngineType.SENSEVOICE
                        OfflinePreferences.setEngineType(context, OfflineEngineType.SENSEVOICE)
                    }
                )

                SettingsDivider()

                ModelOptionCard(
                    title = "Pro (English)",
                    description = "Our most accurate English model. Ideal when every word matters. Slightly slower to respond.",
                    speedLevel = 2f,
                    accuracyLevel = 5f,
                    recommended = false,
                    isSelected = selectedEngineType == OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING,
                    onSelect = {
                        selectedEngineType = OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING
                        OfflinePreferences.setEngineType(context, OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING)
                    }
                )
            }

            // Section 3: Model Packages
            SettingsSectionHeader(
                title = "Model Packages",
                description = "Download and manage offline voice recognition models on this device"
            )
            SettingsJointCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(FluenceSpacing.Base)
                ) {
                    ModelDownloadCard(
                        title = "Everyday",
                        sizeEstimate = "~35 MB",
                        isReady = tinyAsrReady,
                        isVerifying = tinyAsrVerifying,
                        isCorrupt = tinyAsrCorrupt,
                        diskSize = tinyAsrSize,
                        downloadState = tinyAsrDownloadProgress.state.name,
                        bytesDownloaded = tinyAsrDownloadProgress.bytesDownloaded,
                        totalBytes = tinyAsrDownloadProgress.totalBytes,
                        errorMessage = tinyAsrDownloadProgress.errorMessage,
                        onDownload = { coroutineScope.launch { TinyAsrModelManager.downloadModel(context) } },
                        onCancel = { TinyAsrModelManager.cancelDownload() },
                        onDelete = {
                            coroutineScope.launch {
                                TinyAsrModelManager.deleteModel(context)
                                tinyAsrReady = false
                                tinyAsrCorrupt = false
                                tinyAsrSize = 0
                                if (selectedEngineType == OfflineEngineType.TINYASR_EN_RU_UK) {
                                    offlineEnabled = false
                                    OfflinePreferences.setOfflineModeEnabled(context, false)
                                }
                                FeedbackBus.show("Everyday model deleted.")
                            }
                        }
                    )
                }

                SettingsDivider()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(FluenceSpacing.Base)
                ) {
                    ModelDownloadCard(
                        title = "Fast (English)",
                        sizeEstimate = "~142 MB",
                        isReady = v2SmallReady,
                        isVerifying = v2SmallVerifying,
                        isCorrupt = v2SmallCorrupt,
                        diskSize = v2SmallSize,
                        downloadState = v2SmallDownloadProgress.state.name,
                        bytesDownloaded = v2SmallDownloadProgress.bytesDownloaded,
                        totalBytes = v2SmallDownloadProgress.totalBytes,
                        errorMessage = v2SmallDownloadProgress.errorMessage,
                        onDownload = { coroutineScope.launch { MoonshineV2ModelManager.downloadModel(context, MoonshineV2ModelType.SMALL) } },
                        onCancel = { MoonshineV2ModelManager.cancelDownload(MoonshineV2ModelType.SMALL) },
                        onDelete = {
                            coroutineScope.launch {
                                MoonshineV2ModelManager.deleteModel(context, MoonshineV2ModelType.SMALL)
                                v2SmallReady = false
                                v2SmallCorrupt = false
                                v2SmallSize = 0
                                if (selectedEngineType == OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING) {
                                    offlineEnabled = false
                                    OfflinePreferences.setOfflineModeEnabled(context, false)
                                }
                                FeedbackBus.show("Fast (English) model deleted.")
                            }
                        }
                    )
                }

                SettingsDivider()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(FluenceSpacing.Base)
                ) {
                    ModelDownloadCard(
                        title = "Fast (Multilingual)",
                        sizeEstimate = "~239 MB",
                        isReady = modelReady,
                        isVerifying = modelVerifying,
                        isCorrupt = modelCorrupt,
                        diskSize = modelSize,
                        downloadState = downloadProgress.state.name,
                        bytesDownloaded = downloadProgress.bytesDownloaded,
                        totalBytes = downloadProgress.totalBytes,
                        errorMessage = downloadProgress.errorMessage,
                        onDownload = { coroutineScope.launch { ModelAssetManager.downloadModel(context) } },
                        onCancel = { ModelAssetManager.cancelDownload() },
                        onDelete = {
                            coroutineScope.launch {
                                ModelAssetManager.deleteModel(context)
                                modelReady = false
                                modelCorrupt = false
                                modelSize = 0
                                if (selectedEngineType == OfflineEngineType.SENSEVOICE) {
                                    offlineEnabled = false
                                    OfflinePreferences.setOfflineModeEnabled(context, false)
                                }
                                FeedbackBus.show("Fast (Multilingual) model deleted.")
                            }
                        }
                    )
                }

                SettingsDivider()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(FluenceSpacing.Base)
                ) {
                    ModelDownloadCard(
                        title = "Pro (English)",
                        sizeEstimate = "~269 MB",
                        isReady = v2MediumReady,
                        isVerifying = v2MediumVerifying,
                        isCorrupt = v2MediumCorrupt,
                        diskSize = v2MediumSize,
                        downloadState = v2MediumDownloadProgress.state.name,
                        bytesDownloaded = v2MediumDownloadProgress.bytesDownloaded,
                        totalBytes = v2MediumDownloadProgress.totalBytes,
                        errorMessage = v2MediumDownloadProgress.errorMessage,
                        onDownload = { coroutineScope.launch { MoonshineV2ModelManager.downloadModel(context, MoonshineV2ModelType.MEDIUM) } },
                        onCancel = { MoonshineV2ModelManager.cancelDownload(MoonshineV2ModelType.MEDIUM) },
                        onDelete = {
                            coroutineScope.launch {
                                MoonshineV2ModelManager.deleteModel(context, MoonshineV2ModelType.MEDIUM)
                                v2MediumReady = false
                                v2MediumCorrupt = false
                                v2MediumSize = 0
                                if (selectedEngineType == OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING) {
                                    offlineEnabled = false
                                    OfflinePreferences.setOfflineModeEnabled(context, false)
                                }
                                FeedbackBus.show("Pro (English) model deleted.")
                            }
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(FluenceSpacing.Xxl))
        }
    }
}

@Composable
private fun ModelOptionCard(
    title: String,
    description: String,
    speedLevel: Float,
    accuracyLevel: Float,
    recommended: Boolean,
    isSelected: Boolean,
    onSelect: () -> Unit
) {
    val colors = PrecisionTheme.colors
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (isSelected) colors.textPrimary.copy(alpha = 0.06f) else androidx.compose.ui.graphics.Color.Transparent)
            .pressScale(interaction)
            .selectable(
                selected = isSelected,
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.RadioButton,
                onClick = onSelect
            )
            .padding(horizontal = FluenceSpacing.Base, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(
                selected = isSelected,
                onClick = null,
                colors = RadioButtonDefaults.colors(
                    selectedColor = colors.selectedControl,
                    unselectedColor = colors.textSecondary
                )
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = title,
                color = colors.textPrimary,
                style = FluenceTypography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (recommended) {
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .background(colors.textPrimary, CircleShape)
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = "Recommended",
                        color = if (colors.isLight) androidx.compose.ui.graphics.Color.White else colors.canvas,
                        style = FluenceTypography.labelSmall,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(modifier = Modifier.width(34.dp))
            Text(
                text = description,
                color = colors.textSecondary,
                style = FluenceTypography.bodySmall
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            MetricBar(label = "Speed", level = speedLevel)
            Spacer(modifier = Modifier.width(12.dp))
            MetricBar(label = "Accuracy", level = accuracyLevel)
        }
    }
}

@Composable
private fun MetricBar(label: String, level: Float, maxLevel: Int = 5) {
    val colors = PrecisionTheme.colors
    val safeLevel = level.coerceIn(0f, maxLevel.toFloat())
    val formattedLevel = if (safeLevel % 1f == 0f) {
        safeLevel.toInt().toString()
    } else {
        safeLevel.toString()
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics { contentDescription = "$label $formattedLevel out of $maxLevel" }
    ) {
        Text(
            text = label,
            color = colors.textTertiary,
            style = FluenceTypography.labelSmall,
            modifier = Modifier.width(52.dp)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(maxLevel) { index ->
                val fillFraction = (safeLevel - index).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .width(14.dp)
                        .height(6.dp)
                        .clip(CircleShape)
                        .background(colors.outlineSubtle)
                ) {
                    if (fillFraction > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(fillFraction)
                                .height(6.dp)
                                .background(colors.success)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelDownloadCard(
    title: String,
    sizeEstimate: String,
    isReady: Boolean,
    isVerifying: Boolean,
    isCorrupt: Boolean,
    diskSize: Long,
    downloadState: String,
    bytesDownloaded: Long,
    totalBytes: Long,
    errorMessage: String?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = PrecisionTheme.colors
    // Destructive model delete confirms first (Windows parity) — hundreds
    // of MB re-download is not a one-tap action.
    var showDeleteConfirm by remember { mutableStateOf(false) }
    Text(
        text = title,
        color = colors.textPrimary,
        style = FluenceTypography.labelLarge,
    )
    Spacer(modifier = Modifier.height(8.dp))

    if (isReady) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Status: Ready",
                    color = colors.textPrimary,
                    style = FluenceTypography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Storage: ${(diskSize / (1024 * 1024))} MB",
                    color = colors.textSecondary,
                    style = FluenceTypography.bodySmall
                )
            }

            Button(
                onClick = { showDeleteConfirm = true },
                colors = ButtonDefaults.buttonColors(containerColor = colors.buttonSubtle),
                shape = FluenceShapes.Medium,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = FluenceSpacing.Xxl)
            ) {
                Text("Delete Model", color = colors.errorText, style = FluenceTypography.labelMedium)
            }
        }
    if (showDeleteConfirm) {
        FluenceConfirmDialog(
            title = "Delete Model",
            message = "Are you sure you want to delete the $title model files to free space ($sizeEstimate)?",
            confirmLabel = "Delete Model",
            destructive = true,
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            },
            onDismiss = { showDeleteConfirm = false }
        )
    }
    } else if (isVerifying) {
        Text(
            text = "Verifying model integrity…",
            color = colors.textSecondary,
            style = FluenceTypography.labelLarge
        )
    } else if (isCorrupt) {
        Text(
            text = "Model is corrupted. Re-download required.",
            color = colors.errorText,
            style = FluenceTypography.bodySmall
        )
        Spacer(modifier = Modifier.height(12.dp))
        Button(
            onClick = onDownload,
            colors = ButtonDefaults.buttonColors(containerColor = colors.buttonSecondary),
            shape = FluenceShapes.Medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Re-download Model ($sizeEstimate)", color = colors.textPrimary, style = FluenceTypography.labelLarge)
        }
    } else {
        when (downloadState) {
            "DOWNLOADING", "VERIFYING" -> {
                val progressPercentage = if (totalBytes > 0) {
                    bytesDownloaded.toFloat() / totalBytes.toFloat()
                } else 0f
                val percentInt = (progressPercentage * 100).toInt()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (downloadState == "VERIFYING") "Verifying…" else "Downloading…",
                        color = colors.textPrimary,
                        style = FluenceTypography.labelLarge
                    )
                    Text(
                        text = "$percentInt%",
                        color = colors.textSecondary,
                        style = FluenceTypography.labelLarge,
                    )
                }

                Spacer(modifier = Modifier.height(FluenceSpacing.Sm))

                LinearProgressIndicator(
                    progress = { progressPercentage },
                    color = colors.textPrimary,
                    trackColor = colors.textPrimary.copy(alpha = 0.1f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .semantics { stateDescription = "$percentInt%" }
                )

                Spacer(modifier = Modifier.height(FluenceSpacing.Md))

                Button(
                    onClick = onCancel,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.panelElevated),
                    shape = FluenceShapes.Medium
                ) {
                    Text("Cancel", color = colors.textPrimary)
                }
            }
            "FAILED" -> {
                Text(
                    text = "Download failed: ${errorMessage ?: "Unknown error"}",
                    color = colors.errorText,
                    style = FluenceTypography.bodySmall
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = onDownload,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.buttonSecondary),
                    shape = FluenceShapes.Medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Retry Download ($sizeEstimate)", color = colors.textPrimary, style = FluenceTypography.labelLarge)
                }
            }
            else -> {
                Text(
                text = "Model not installed.",
                color = colors.textSecondary,
                style = FluenceTypography.labelLarge
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = onDownload,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.buttonSecondary),
                    shape = FluenceShapes.Medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Download Model ($sizeEstimate)", color = colors.textPrimary, style = FluenceTypography.labelLarge)
                }
            }
        }
    }
}
