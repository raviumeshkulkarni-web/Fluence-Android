package com.groq.voicetyper.ui

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.rotate
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.unit.dp
import com.groq.voicetyper.AudioFocusMode
import com.groq.voicetyper.AudioFocusPreferences
import com.groq.voicetyper.PrivacyPreferences
import com.groq.voicetyper.SecurityUtils
import com.groq.voicetyper.SettingsDivider
import com.groq.voicetyper.SettingsJointCard
import com.groq.voicetyper.SettingsSectionHeader
import com.groq.voicetyper.SettingsTopBar
import com.groq.voicetyper.navigation.Screen
import com.groq.voicetyper.offline.ModelAssetManager
import com.groq.voicetyper.offline.OfflineEngineType
import com.groq.voicetyper.offline.OfflinePreferences
import com.groq.voicetyper.pressScale
import com.groq.voicetyper.theme.AccentPreset
import com.groq.voicetyper.theme.AccentThemePrefKey
import com.groq.voicetyper.theme.FluenceMotion
import com.groq.voicetyper.theme.FluencePrefsName
import com.groq.voicetyper.theme.FluenceShapes
import com.groq.voicetyper.theme.FluenceSpacing
import com.groq.voicetyper.theme.FluenceTypography
import com.groq.voicetyper.theme.LocalMotionPreferences
import com.groq.voicetyper.theme.PrecisionTheme
import com.groq.voicetyper.theme.ThemeModeDark
import com.groq.voicetyper.theme.ThemeModeLight
import com.groq.voicetyper.theme.ThemeModeSystem
import com.groq.voicetyper.theme.ThemePrefKey
import com.groq.voicetyper.theme.getAccentPreset
import com.groq.voicetyper.theme.getThemeMode
import com.groq.voicetyper.theme.resolveDarkTheme
import com.groq.voicetyper.theme.setAccentPreset
import com.groq.voicetyper.theme.setThemeMode
import com.groq.voicetyper.ui.icons.FluenceIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
private fun SettingsNavRow(
    icon: ImageVector,
    title: String,
    summary: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = PrecisionTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = FluenceSpacing.Xxl)
            .pressScale(interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClickLabel = "Open $title",
                role = Role.Button,
                onClick = onClick
            )
            .padding(horizontal = FluenceSpacing.Base, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(22.dp)
        )

        Spacer(modifier = Modifier.width(FluenceSpacing.Base))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = colors.textPrimary,
                style = FluenceTypography.titleMedium
            )
            Spacer(modifier = Modifier.height(FluenceSpacing.Xxs))
            Text(
                text = summary,
                color = colors.textSecondary,
                style = FluenceTypography.bodySmall
            )
        }

        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
fun SettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateTo: (Screen) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = PrecisionTheme.colors
    val context = LocalContext.current

    val sttPreset = remember { mutableStateOf("groq") }
    val sttModel = remember { mutableStateOf("whisper-large-v3") }
    val llmPreset = remember { mutableStateOf("groq") }
    val llmModel = remember { mutableStateOf("llama-3.3-70b-versatile") }
    val offlineEnabled = remember { mutableStateOf(false) }
    val modelReady = remember { mutableStateOf(false) }
    val audioFocusMode = remember { mutableStateOf(AudioFocusMode.OFF) }
    val excludedAppCount = remember { mutableStateOf(0) }
    val prefs = remember {
        context.getSharedPreferences(FluencePrefsName, Context.MODE_PRIVATE)
    }
    val themeMode = remember { mutableStateOf(getThemeMode(prefs)) }
    val accentPreset = remember { mutableStateOf(getAccentPreset(prefs)) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                ThemePrefKey -> themeMode.value = getThemeMode(prefs)
                AccentThemePrefKey -> accentPreset.value = getAccentPreset(prefs)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            sttPreset.value = SecurityUtils.getSttPreset(context)
            sttModel.value = SecurityUtils.getSttModel(context, sttPreset.value)
            llmPreset.value = SecurityUtils.getLlmPreset(context)
            llmModel.value = SecurityUtils.getLlmModel(context, llmPreset.value)
            offlineEnabled.value = OfflinePreferences.isOfflineModeEnabled(context)
            modelReady.value = offlineModelReady(context)
            audioFocusMode.value = AudioFocusPreferences.getMode(context)
            excludedAppCount.value = PrivacyPreferences.getExcludedPackages(context).size
        }
    }

    val providerLabel = when (sttPreset.value) {
        "groq" -> "Groq"
        "mistral" -> "Mistral"
        "custom" -> "Custom"
        else -> "Not configured"
    }

    val llmProviderLabel = when (llmPreset.value) {
        "groq" -> "Groq"
        "mistral" -> "Mistral"
        "custom" -> "Custom"
        else -> "Not configured"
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
            SettingsTopBar(
                title = "Settings",
                onBack = onNavigateBack
            )

            // Section 1: Transcription
            SettingsSectionHeader(
                title = "Transcription",
                description = "Speech recognition and AI intelligence engines"
            )
            SettingsJointCard {
                SettingsNavRow(
                    icon = FluenceIcons.Mic,
                    title = "AI Transcription",
                    summary = "$providerLabel \u00b7 ${sttModel.value}",
                    onClick = { onNavigateTo(Screen.SttConfig) }
                )
                SettingsDivider()
                SettingsNavRow(
                    icon = FluenceIcons.Bot,
                    title = "AI Agent Mode",
                    summary = "$llmProviderLabel \u00b7 ${llmModel.value}",
                    onClick = { onNavigateTo(Screen.AgentConfig) }
                )
                SettingsDivider()
                SettingsNavRow(
                    icon = FluenceIcons.Smartphone,
                    title = "Offline Transcription",
                    summary = when {
                        offlineEnabled.value && modelReady.value -> "Active \u00b7 Model ready"
                        modelReady.value -> "Model installed \u00b7 Disabled"
                        else -> "Model not installed"
                    },
                    onClick = { onNavigateTo(Screen.OfflineConfig) }
                )
            }

            // Section 2: System & Privacy
            SettingsSectionHeader(
                title = "System & Privacy",
                description = "Permissions, sync, background services, and app exclusions"
            )
            SettingsJointCard {
                SettingsNavRow(
                    icon = FluenceIcons.Shield,
                    title = "Permissions & Services",
                    summary = "Microphone, overlay, accessibility, battery",
                    onClick = { onNavigateTo(Screen.Permissions) }
                )
                SettingsDivider()
                SettingsNavRow(
                    icon = FluenceIcons.Lock,
                    title = "Privacy & App Exclusions",
                    summary = when (excludedAppCount.value) {
                        0 -> "Disabled"
                        1 -> "Active \u00b7 1 app excluded"
                        else -> "Active \u00b7 ${excludedAppCount.value} apps excluded"
                    },
                    onClick = { onNavigateTo(Screen.PrivacyExclusions) }
                )
                SettingsDivider()
                SettingsNavRow(
                    icon = FluenceIcons.RefreshCw,
                    title = "Google Drive Sync",
                    summary = "Cloud backup \u00b7 Cross-device sync",
                    onClick = { onNavigateTo(Screen.SyncConfig) }
                )
                SettingsDivider()
                SettingsNavRow(
                    icon = FluenceIcons.CircleDot,
                    title = "Floating Bubble",
                    summary = "Personalize the bubble look",
                    onClick = { onNavigateTo(Screen.BubbleSettings) }
                )
            }

            // Section 3: Preferences
            SettingsSectionHeader(
                title = "Preferences",
                description = "Audio behavior and visual appearance"
            )
            SettingsJointCard {
                // Audio Focus row
                val audioPressSource = remember { MutableInteractionSource() }
                var audioCardExpanded by rememberSaveable { mutableStateOf(false) }
                val reducedMotion = LocalMotionPreferences.current.reducedMotion
                val audioChevronAngle by animateFloatAsState(
                    targetValue = if (audioCardExpanded) 90f else 0f,
                    animationSpec = if (reducedMotion) snap() else tween(
                        durationMillis = FluenceMotion.durationImmediate,
                        easing = FastOutSlowInEasing
                    ),
                    label = "audio_focus_chevron"
                )
                Column(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = FluenceSpacing.Xxl)
                            .pressScale(audioPressSource)
                            .clickable(
                                interactionSource = audioPressSource,
                                indication = LocalIndication.current,
                                role = Role.Button,
                                onClickLabel = if (audioCardExpanded) "Collapse" else "Expand",
                                onClick = { audioCardExpanded = !audioCardExpanded }
                            )
                            .padding(horizontal = FluenceSpacing.Base, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = FluenceIcons.Volume2,
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier.size(22.dp)
                        )

                        Spacer(modifier = Modifier.width(FluenceSpacing.Base))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Media playback while dictating",
                                color = colors.textPrimary,
                                style = FluenceTypography.titleMedium
                            )
                            Spacer(modifier = Modifier.height(FluenceSpacing.Xxs))
                            Text(
                                text = when (audioFocusMode.value) {
                                    AudioFocusMode.DUCK -> "Duck other apps' audio while recording"
                                    AudioFocusMode.PAUSE -> "Pause other apps' audio while recording"
                                    else -> "Play through while dictating"
                                },
                                color = colors.textSecondary,
                                style = FluenceTypography.bodySmall
                            )
                        }

                        Spacer(modifier = Modifier.width(FluenceSpacing.Base))

                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier
                                .size(20.dp)
                                .rotate(audioChevronAngle)
                        )
                    }

                    AnimatedVisibility(
                        visible = audioCardExpanded,
                        enter = if (reducedMotion) EnterTransition.None
                        else fadeIn(tween(FluenceMotion.durationStructural, easing = FastOutSlowInEasing)) +
                            expandVertically(tween(FluenceMotion.durationStructural, easing = FastOutSlowInEasing)),
                        exit = if (reducedMotion) ExitTransition.None
                        else fadeOut(tween(FluenceMotion.durationStructural, easing = FastOutSlowInEasing)) +
                            shrinkVertically(tween(FluenceMotion.durationStructural, easing = FastOutSlowInEasing)),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = FluenceSpacing.Base, end = FluenceSpacing.Base, bottom = 14.dp)
                        ) {
                            val focusOptions = remember {
                                listOf(
                                    SegmentChoice(label = "Off", accessibilityLabel = "Play through while dictating"),
                                    SegmentChoice(label = "Duck", accessibilityLabel = "Duck other apps audio while recording"),
                                    SegmentChoice(label = "Pause", accessibilityLabel = "Pause other apps audio while recording"),
                                )
                            }
                            val selectedFocusIndex = when (audioFocusMode.value) {
                                AudioFocusMode.DUCK -> 1
                                AudioFocusMode.PAUSE -> 2
                                else -> 0
                            }
                            FluenceSegmentedControl(
                                options = focusOptions,
                                selectedIndex = selectedFocusIndex,
                                onSelect = { index ->
                                    val mode = when (index) {
                                        1 -> AudioFocusMode.DUCK
                                        2 -> AudioFocusMode.PAUSE
                                        else -> AudioFocusMode.OFF
                                    }
                                    audioFocusMode.value = mode
                                    AudioFocusPreferences.setMode(context, mode)
                                }
                            )
                        }
                    }
                }

                SettingsDivider()

                // Appearance row
                val appearancePressSource = remember { MutableInteractionSource() }
                val effectiveDark = resolveDarkTheme(themeMode.value)
                val appearanceSummary = when (themeMode.value) {
                    ThemeModeSystem -> "Follow phone \u00b7 currently ${if (effectiveDark) "dark" else "light"} \u00b7 ${accentPreset.value.label}"
                    ThemeModeLight -> "Light surfaces \u00b7 ${accentPreset.value.label} accents"
                    else -> "Signature dark surfaces \u00b7 ${accentPreset.value.label} accents"
                }
                var appearanceExpanded by rememberSaveable { mutableStateOf(false) }
                val appearanceReducedMotion = LocalMotionPreferences.current.reducedMotion
                val appearanceChevronAngle by animateFloatAsState(
                    targetValue = if (appearanceExpanded) 90f else 0f,
                    animationSpec = if (appearanceReducedMotion) snap() else tween(
                        durationMillis = FluenceMotion.durationImmediate,
                        easing = FastOutSlowInEasing
                    ),
                    label = "appearance_chevron"
                )
                Column(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = FluenceSpacing.Xxl)
                            .pressScale(appearancePressSource)
                            .clickable(
                                interactionSource = appearancePressSource,
                                indication = LocalIndication.current,
                                role = Role.Button,
                                onClickLabel = if (appearanceExpanded) "Collapse" else "Expand",
                                onClick = { appearanceExpanded = !appearanceExpanded }
                            )
                            .padding(horizontal = FluenceSpacing.Base, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (effectiveDark) FluenceIcons.Sun else FluenceIcons.Moon,
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier.size(22.dp)
                        )

                        Spacer(modifier = Modifier.width(FluenceSpacing.Base))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Appearance",
                                color = colors.textPrimary,
                                style = FluenceTypography.titleMedium
                            )
                            Spacer(modifier = Modifier.height(FluenceSpacing.Xxs))
                            Text(
                                text = appearanceSummary,
                                color = colors.textSecondary,
                                style = FluenceTypography.bodySmall
                            )
                        }

                        Spacer(modifier = Modifier.width(FluenceSpacing.Base))

                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier
                                .size(20.dp)
                                .rotate(appearanceChevronAngle)
                        )
                    }

                    AnimatedVisibility(
                        visible = appearanceExpanded,
                        enter = if (appearanceReducedMotion) EnterTransition.None
                        else fadeIn(tween(FluenceMotion.durationStructural, easing = FastOutSlowInEasing)) +
                            expandVertically(tween(FluenceMotion.durationStructural, easing = FastOutSlowInEasing)),
                        exit = if (appearanceReducedMotion) ExitTransition.None
                        else fadeOut(tween(FluenceMotion.durationStructural, easing = FastOutSlowInEasing)) +
                            shrinkVertically(tween(FluenceMotion.durationStructural, easing = FastOutSlowInEasing)),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = FluenceSpacing.Base, end = FluenceSpacing.Base, bottom = 14.dp)
                        ) {
                            val themeOptions = remember {
                                listOf(
                                    SegmentChoice(label = "System", accessibilityLabel = "Follow system day night theme"),
                                    SegmentChoice(label = "Light", accessibilityLabel = "Light theme"),
                                    SegmentChoice(label = "Dark", accessibilityLabel = "Dark theme"),
                                )
                            }
                            val selectedThemeIndex = when (themeMode.value) {
                                ThemeModeSystem -> 0
                                ThemeModeLight -> 1
                                else -> 2
                            }
                            FluenceSegmentedControl(
                                options = themeOptions,
                                selectedIndex = selectedThemeIndex,
                                onSelect = { index ->
                                    val mode = when (index) {
                                        0 -> ThemeModeSystem
                                        1 -> ThemeModeLight
                                        else -> ThemeModeDark
                                    }
                                    themeMode.value = mode
                                    setThemeMode(prefs, mode)
                                }
                            )

                            Spacer(modifier = Modifier.height(FluenceSpacing.Base))
                            Text(
                                text = "Accent theme",
                                color = colors.textPrimary,
                                style = FluenceTypography.titleSmall
                            )
                            Spacer(modifier = Modifier.height(FluenceSpacing.Xxs))
                            Text(
                                text = "Choose an accent for controls and charts. The logo, floating bubble, and Agent Mode colors stay unchanged.",
                                color = colors.textSecondary,
                                style = FluenceTypography.bodySmall
                            )
                            Spacer(modifier = Modifier.height(FluenceSpacing.Sm))
                            AccentPresetSelector(
                                selected = accentPreset.value,
                                onSelect = { preset ->
                                    accentPreset.value = preset
                                    setAccentPreset(prefs, preset)
                                },
                            )
                        }
                    }
                }
            }

            // Section 4: About
            SettingsSectionHeader(
                title = "About",
                description = "Version, licenses, and diagnostics"
            )
            SettingsJointCard {
                SettingsNavRow(
                    icon = FluenceIcons.Info,
                    title = "About",
                    summary = "Version \u00b7 Licenses",
                    onClick = { onNavigateTo(Screen.About) }
                )
            }

            Spacer(modifier = Modifier.height(FluenceSpacing.Xl))
        }
    }
}

private fun offlineModelReady(context: Context): Boolean {
    return when (OfflinePreferences.getEngineType(context)) {
        OfflineEngineType.SENSEVOICE -> ModelAssetManager.isModelReadySync(context)
        OfflineEngineType.TINYASR_EN_RU_UK ->
            com.groq.voicetyper.offline.tinyasr.TinyAsrModelManager.isModelReadySync(context)
        OfflineEngineType.MOONSHINE_V2_SMALL_STREAMING ->
            com.groq.voicetyper.offline.v2.MoonshineV2ModelManager.isModelReadySync(
                context, com.groq.voicetyper.offline.v2.MoonshineV2ModelType.SMALL)
        OfflineEngineType.MOONSHINE_V2_MEDIUM_STREAMING ->
            com.groq.voicetyper.offline.v2.MoonshineV2ModelManager.isModelReadySync(
                context, com.groq.voicetyper.offline.v2.MoonshineV2ModelType.MEDIUM)
    }
}

@Composable
private fun AccentPresetSelector(
    selected: AccentPreset,
    onSelect: (AccentPreset) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(FluenceSpacing.Xs),
    ) {
        AccentPreset.values().forEach { preset ->
            AccentPresetOption(
                preset = preset,
                selected = preset == selected,
                onSelect = { onSelect(preset) },
            )
        }
    }
}

@Composable
private fun AccentPresetOption(
    preset: AccentPreset,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val colors = PrecisionTheme.colors
    val shape = FluenceShapes.Small

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(if (selected) colors.buttonSubtle else Color.Transparent)
            .border(
                width = 1.dp,
                color = if (selected) colors.brandCyan else colors.outlineSubtle,
                shape = shape,
            )
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(horizontal = FluenceSpacing.Base, vertical = FluenceSpacing.Sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .border(1.dp, colors.outlineSubtle, CircleShape),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(preset.dark),
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(preset.light),
            )
        }
        Spacer(modifier = Modifier.width(FluenceSpacing.Sm))
        Text(
            text = preset.label,
            color = colors.textPrimary,
            style = FluenceTypography.labelLarge,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(FluenceSpacing.Base))
        Box(
            modifier = Modifier
                .size(20.dp)
                .border(
                    width = 1.5.dp,
                    color = if (selected) colors.brandCyan else colors.textTertiary,
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(colors.brandCyan, CircleShape),
                )
            }
        }
    }
}
