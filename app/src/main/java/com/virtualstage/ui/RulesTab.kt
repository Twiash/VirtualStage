package com.virtualstage.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PhonelinkLock
import androidx.compose.material.icons.rounded.PhonelinkSetup
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.virtualstage.BuildConfig
import com.virtualstage.R
import com.virtualstage.model.AdbBridgeStatus
import com.virtualstage.model.BackendMode
import com.virtualstage.model.ConfigBackupCodec
import com.virtualstage.model.RuntimeMode
import com.virtualstage.model.StageConfig
import com.virtualstage.receiver.StageNotificationHelper
import com.virtualstage.service.FloatingPreviewPreferences
import com.virtualstage.ui.theme.ThemeSettings
import com.virtualstage.util.AppLocaleHelper
import com.virtualstage.util.UpdateChecker
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class VdPreset(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val labelRes: Int
)

private val VD_PRESETS = listOf(
    VdPreset(720, 1280, 320, R.string.vd_preset_compact),
    VdPreset(1080, 2400, 420, R.string.vd_preset_phone_hd),
    VdPreset(1200, 1920, 320, R.string.vd_preset_tablet)
)

private val BRIDGE_VD_PRESETS = listOf(
    VdPreset(1280, 720, 320, R.string.adb_bridge_preset_720p),
    VdPreset(1920, 1080, 320, R.string.adb_bridge_preset_1080p)
)

private val TIMEOUT_PRESETS = listOf(30, 60, 120, 240, 480)
private const val GITHUB_REPO_URL = "https://github.com/Linoleic/VirtualStage"

@Composable
fun RulesTab(
    isWide: Boolean,
    config: StageConfig,
    adbBridgeStatus: AdbBridgeStatus = AdbBridgeStatus(),
    activeRuntimeMode: RuntimeMode = RuntimeMode.NONE,
    shizukuAvailable: Boolean = false,
    shizukuPermissionGranted: Boolean = false,
    shizukuBound: Boolean = false,
    blackoutCountdownSec: Int = 0,
    onChange: (StageConfig) -> Unit,
    onResetDefaults: () -> Unit,
    onTestBlackout5s: () -> Unit = {},
    onToggleBlackout: () -> Unit = {},
    onRequestShizukuPermission: () -> Unit = {},
    onNotificationPermissionGranted: () -> Unit = {}
) {
    var showResetDialog by remember { mutableStateOf(false) }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.reset_confirm_title)) },
            text = { Text(stringResource(R.string.reset_confirm_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        onResetDefaults()
                    }
                ) {
                    Text(stringResource(R.string.dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    if (isWide) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    BackendModeCard(
                        config = config,
                        activeRuntimeMode = activeRuntimeMode,
                        shizukuAvailable = shizukuAvailable,
                        shizukuPermissionGranted = shizukuPermissionGranted,
                        shizukuBound = shizukuBound,
                        onChange = onChange,
                        onRequestShizukuPermission = onRequestShizukuPermission
                    )
                }
                item {
                    PowerAndLockCard(
                        config = config,
                        activeRuntimeMode = activeRuntimeMode,
                        blackoutCountdownSec = blackoutCountdownSec,
                        onChange = onChange,
                        onTestBlackout5s = onTestBlackout5s,
                        onToggleBlackout = onToggleBlackout,
                        onNotificationPermissionGranted = onNotificationPermissionGranted
                    )
                }
                item { VirtualDisplayAndFloatingCard(config = config, onChange = onChange) }
                item {
                    ConfigManagementCard(
                        config = config,
                        onImportConfig = onChange,
                        onRequestReset = { showResetDialog = true }
                    )
                }
            }
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item { SafetyCard(config = config, onChange = onChange) }
                item {
                    AdbBridgeCard(
                        config = config,
                        status = adbBridgeStatus,
                        onChange = onChange
                    )
                }
                item { AppearanceCard() }
                item { AboutCard() }
            }
        }
    } else {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                BackendModeCard(
                    config = config,
                    activeRuntimeMode = activeRuntimeMode,
                    shizukuAvailable = shizukuAvailable,
                    shizukuPermissionGranted = shizukuPermissionGranted,
                    shizukuBound = shizukuBound,
                    onChange = onChange,
                    onRequestShizukuPermission = onRequestShizukuPermission
                )
            }
            item {
                PowerAndLockCard(
                    config = config,
                    activeRuntimeMode = activeRuntimeMode,
                    blackoutCountdownSec = blackoutCountdownSec,
                    onChange = onChange,
                    onTestBlackout5s = onTestBlackout5s,
                    onToggleBlackout = onToggleBlackout,
                    onNotificationPermissionGranted = onNotificationPermissionGranted
                )
            }
            item { VirtualDisplayAndFloatingCard(config = config, onChange = onChange) }
            item {
                AdbBridgeCard(
                    config = config,
                    status = adbBridgeStatus,
                    onChange = onChange
                )
            }
            item { SafetyCard(config = config, onChange = onChange) }
            item { AppearanceCard() }
            item {
                ConfigManagementCard(
                    config = config,
                    onImportConfig = onChange,
                    onRequestReset = { showResetDialog = true }
                )
            }
            item { AboutCard() }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun BackendModeCard(
    config: StageConfig,
    activeRuntimeMode: RuntimeMode,
    shizukuAvailable: Boolean,
    shizukuPermissionGranted: Boolean,
    shizukuBound: Boolean,
    onChange: (StageConfig) -> Unit,
    onRequestShizukuPermission: () -> Unit
) {
    SettingsCard {
        SettingsSectionHeader(
            icon = Icons.Rounded.PhonelinkSetup,
            title = stringResource(R.string.rules_section_backend),
            subtitle = stringResource(R.string.backend_mode_desc),
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            iconTint = MaterialTheme.colorScheme.onSecondaryContainer
        )
        if (!com.virtualstage.BuildConfig.SHIZUKU_ONLY) {
            val modes = BackendMode.entries
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { index, mode ->
                    val label = when (mode) {
                        BackendMode.AUTO -> stringResource(R.string.backend_mode_auto)
                        BackendMode.ROOT_LSPOSED -> stringResource(R.string.backend_mode_root)
                        BackendMode.SHIZUKU -> stringResource(R.string.backend_mode_shizuku)
                    }
                    SegmentedButton(
                        selected = config.backendMode == mode,
                        onClick = { onChange(config.copy(backendMode = mode)) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                        icon = {}
                    ) {
                        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        val statusText = when {
            shizukuBound -> stringResource(R.string.shizuku_status_connected)
            shizukuAvailable && shizukuPermissionGranted -> stringResource(R.string.shizuku_status_ready)
            shizukuAvailable -> stringResource(R.string.shizuku_status_need_auth)
            else -> stringResource(R.string.shizuku_status_not_running)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ValueBadge(
                text = statusText,
                active = shizukuBound || (shizukuAvailable && shizukuPermissionGranted)
            )
            Spacer(Modifier.weight(1f))
            if (shizukuAvailable && !shizukuPermissionGranted) {
                FilledTonalButton(onClick = onRequestShizukuPermission) {
                    Text(stringResource(R.string.shizuku_action_authorize), maxLines = 1)
                }
            }
        }
        if (activeRuntimeMode == RuntimeMode.SHIZUKU) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            ) {
                Text(
                    text = stringResource(R.string.shizuku_lite_notice),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }
    }
}

@Composable
private fun PowerAndLockCard(
    config: StageConfig,
    activeRuntimeMode: RuntimeMode = RuntimeMode.NONE,
    blackoutCountdownSec: Int = 0,
    onChange: (StageConfig) -> Unit,
    onTestBlackout5s: () -> Unit = {},
    onToggleBlackout: () -> Unit = {},
    onNotificationPermissionGranted: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasNotifPerm by remember {
        mutableStateOf(StageNotificationHelper.hasNotificationPermission(context))
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val nowGranted = StageNotificationHelper.hasNotificationPermission(context)
                val becameGranted = !hasNotifPerm && nowGranted
                hasNotifPerm = nowGranted
                if (becameGranted) {
                    onNotificationPermissionGranted()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val nowGranted = granted || StageNotificationHelper.hasNotificationPermission(context)
        hasNotifPerm = nowGranted
        if (nowGranted) {
            onNotificationPermissionGranted()
        }
    }

    fun requestOrOpenNotifPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hasNotifPerm) return
        val activity = context as? Activity
        val prompted = StageNotificationHelper.hasPromptedNotificationPermission(context)
        val canAskAgain = !prompted || (
            activity != null && ActivityCompat.shouldShowRequestPermissionRationale(
                activity,
                Manifest.permission.POST_NOTIFICATIONS
            )
            )
        if (canAskAgain) {
            StageNotificationHelper.markNotificationPermissionPrompted(context)
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            StageNotificationHelper.openNotificationSettings(context)
        }
    }

    val hasHookCaps = activeRuntimeMode != RuntimeMode.SHIZUKU && config.backendMode != BackendMode.SHIZUKU
    val planAOverridesPowerKey = hasHookCaps && config.lockScreenKeepAlive && config.powerKeyStageAndLock
    var blackoutExpanded by remember(planAOverridesPowerKey, hasHookCaps) { mutableStateOf(hasHookCaps && !planAOverridesPowerKey) }

    SettingsCard {
        SettingsSectionHeader(
            icon = Icons.Rounded.PhonelinkLock,
            title = stringResource(R.string.rules_section_power_lock),
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            iconTint = MaterialTheme.colorScheme.onPrimaryContainer
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            RuleToggleItem(
                title = stringResource(R.string.rule_lock_keep_alive_title),
                description = if (hasHookCaps) {
                    stringResource(R.string.rule_lock_keep_alive_desc)
                } else {
                    stringResource(R.string.rule_requires_full_mode_hint)
                },
                checked = config.lockScreenKeepAlive,
                enabled = hasHookCaps,
                onCheckedChange = { onChange(config.copy(lockScreenKeepAlive = it)) }
            )
            SettingsDivider()
            RuleToggleItem(
                title = stringResource(R.string.rule_power_stage_lock_title),
                description = if (hasHookCaps) {
                    stringResource(R.string.rule_power_stage_lock_desc)
                } else {
                    stringResource(R.string.rule_requires_full_mode_hint)
                },
                checked = config.powerKeyStageAndLock,
                enabled = hasHookCaps && config.lockScreenKeepAlive,
                onCheckedChange = { onChange(config.copy(powerKeyStageAndLock = it)) }
            )
            SettingsDivider()
            RuleToggleItem(
                title = stringResource(R.string.rule_auto_leave_title),
                description = if (hasHookCaps) {
                    stringResource(R.string.rule_auto_leave_desc)
                } else {
                    stringResource(R.string.rule_requires_full_mode_hint)
                },
                checked = config.autoStageOnLeave,
                enabled = hasHookCaps,
                onCheckedChange = { onChange(config.copy(autoStageOnLeave = it)) }
            )
            SettingsDivider()
            RuleToggleItem(
                title = stringResource(R.string.rule_mute_staged_title),
                description = stringResource(R.string.rule_mute_staged_desc),
                checked = config.muteStagedApps,
                onCheckedChange = { onChange(config.copy(muteStagedApps = it)) }
            )
            SettingsDivider()
            RuleToggleItem(
                title = stringResource(R.string.rule_persistent_notif_title),
                description = stringResource(R.string.rule_persistent_notif_desc),
                checked = config.persistentStageNotification,
                onCheckedChange = { enabled ->
                    onChange(config.copy(persistentStageNotification = enabled))
                    if (enabled && !hasNotifPerm) {
                        requestOrOpenNotifPermission()
                    }
                }
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotifPerm) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { requestOrOpenNotifPermission() }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.NotificationsOff,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.notif_permission_missing_title),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.notif_permission_missing_desc),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Text(
                        text = stringResource(R.string.notif_permission_action_grant),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { blackoutExpanded = !blackoutExpanded }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.rules_section_blackout),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (!hasHookCaps) {
                            Text(
                                text = stringResource(R.string.rule_requires_full_mode_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else if (planAOverridesPowerKey) {
                            Text(
                                text = stringResource(R.string.rules_blackout_overridden_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Icon(
                        imageVector = if (blackoutExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = stringResource(R.string.rules_blackout_expand_cd),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                AnimatedVisibility(visible = blackoutExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        RuleToggleItem(
                            title = stringResource(R.string.rule_blackout_staged_title),
                            description = stringResource(R.string.rule_blackout_staged_desc),
                            checked = config.powerKeyBlackoutOnStaged,
                            enabled = hasHookCaps && !planAOverridesPowerKey,
                            onCheckedChange = { onChange(config.copy(powerKeyBlackoutOnStaged = it)) }
                        )
                        SettingsDivider()
                        RuleToggleItem(
                            title = stringResource(R.string.rule_blackout_front_title),
                            description = stringResource(R.string.rule_blackout_front_desc),
                            checked = config.powerKeyBlackoutOnWhitelistFront,
                            enabled = hasHookCaps && !planAOverridesPowerKey,
                            onCheckedChange = { onChange(config.copy(powerKeyBlackoutOnWhitelistFront = it)) }
                        )
                        SettingsDivider()
                        Spacer(Modifier.height(4.dp))
                        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                            val testLabel = if (blackoutCountdownSec > 0) {
                                stringResource(R.string.action_testing_blackout_countdown, blackoutCountdownSec)
                            } else {
                                stringResource(R.string.action_test_blackout_5s)
                            }
                            val toggleLabel = stringResource(R.string.action_toggle_blackout)
                            val fontScale = LocalConfiguration.current.fontScale
                            val stackButtons = maxWidth < 290.dp || fontScale > 1.1f ||
                                (maxWidth < 360.dp && (testLabel.length > 10 || toggleLabel.length > 10))
                            val btnPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)

                            if (stackButtons) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    FilledTonalButton(
                                        onClick = onTestBlackout5s,
                                        enabled = hasHookCaps && blackoutCountdownSec == 0,
                                        contentPadding = btnPadding,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Icon(Icons.Rounded.Bedtime, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(text = testLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        onClick = onToggleBlackout,
                                        enabled = hasHookCaps,
                                        contentPadding = btnPadding,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Icon(Icons.Rounded.PhonelinkSetup, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(text = toggleLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    FilledTonalButton(
                                        onClick = onTestBlackout5s,
                                        enabled = hasHookCaps && blackoutCountdownSec == 0,
                                        contentPadding = btnPadding,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Rounded.Bedtime, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(text = testLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        onClick = onToggleBlackout,
                                        enabled = hasHookCaps,
                                        contentPadding = btnPadding,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Rounded.PhonelinkSetup, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(text = toggleLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SafetyCard(
    config: StageConfig,
    onChange: (StageConfig) -> Unit
) {
    var sliderBat by remember { mutableFloatStateOf(config.minBatteryPercent.coerceIn(0, 50).toFloat()) }
    LaunchedEffect(config.minBatteryPercent) {
        sliderBat = config.minBatteryPercent.coerceIn(0, 50).toFloat()
    }

    SettingsCard {
        SettingsSectionHeader(
            icon = Icons.Rounded.Shield,
            title = stringResource(R.string.rules_section_safety),
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            iconTint = MaterialTheme.colorScheme.onTertiaryContainer
        )

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.rule_timeout_title),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = stringResource(R.string.rule_timeout_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TIMEOUT_PRESETS.forEach { minutes ->
                    FilterChip(
                        selected = config.blackoutTimeoutMinutes == minutes,
                        onClick = { onChange(config.copy(blackoutTimeoutMinutes = minutes)) },
                        label = { Text(stringResource(R.string.timeout_minutes, minutes)) }
                    )
                }
            }
        }

        SettingsDivider()

        Column {
            val previewBat = ((sliderBat / 5f).roundToInt() * 5).coerceIn(0, 50)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.rule_battery_title),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                ValueBadge(
                    text = if (previewBat == 0) {
                        stringResource(R.string.rule_battery_off)
                    } else {
                        stringResource(R.string.rule_battery_on, previewBat)
                    },
                    active = previewBat > 0
                )
            }
            Slider(
                value = sliderBat,
                onValueChange = { sliderBat = it },
                onValueChangeFinished = {
                    val snapped = ((sliderBat / 5f).roundToInt() * 5).coerceIn(0, 50)
                    sliderBat = snapped.toFloat()
                    if (snapped != config.minBatteryPercent) {
                        onChange(config.copy(minBatteryPercent = snapped))
                    }
                },
                valueRange = 0f..50f,
                steps = 9
            )
        }

        RuleToggleItem(
            title = stringResource(R.string.rule_low_battery_stop_title),
            description = stringResource(R.string.rule_low_battery_stop_desc),
            checked = config.lowBatteryStopStaged,
            enabled = config.minBatteryPercent > 0,
            onCheckedChange = { onChange(config.copy(lowBatteryStopStaged = it)) }
        )

        SettingsDivider()

        Column {
            var sliderTemp by remember(config.maxBatteryTempC) {
                mutableFloatStateOf(
                    if (config.maxBatteryTempC <= 0) 34f
                    else config.maxBatteryTempC.coerceIn(
                        StageConfig.MIN_BATTERY_TEMP_C,
                        StageConfig.MAX_BATTERY_TEMP_C
                    ).toFloat()
                )
            }
            val previewTemp = sliderTemp.roundToInt().let { if (it <= 34) 0 else it }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.rule_thermal_title),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                ValueBadge(
                    text = if (previewTemp == 0) {
                        stringResource(R.string.rule_thermal_off)
                    } else {
                        stringResource(R.string.rule_thermal_on, previewTemp)
                    },
                    active = previewTemp > 0
                )
            }
            Text(
                text = stringResource(R.string.rule_thermal_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Slider(
                value = sliderTemp,
                onValueChange = { sliderTemp = it },
                onValueChangeFinished = {
                    val snapped = sliderTemp.roundToInt()
                    val targetTemp = if (snapped <= 34) 0 else snapped.coerceIn(
                        StageConfig.MIN_BATTERY_TEMP_C,
                        StageConfig.MAX_BATTERY_TEMP_C
                    )
                    sliderTemp = if (targetTemp == 0) 34f else targetTemp.toFloat()
                    if (targetTemp != config.maxBatteryTempC) {
                        onChange(config.copy(maxBatteryTempC = targetTemp))
                    }
                },
                valueRange = 34f..60f,
                steps = 25
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VirtualDisplayAndFloatingCard(
    config: StageConfig,
    onChange: (StageConfig) -> Unit
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val (mainShort, mainLong, mainDpi) = remember(context, configuration) {
        val wm = context.getSystemService(WindowManager::class.java)
        val bounds = wm?.maximumWindowMetrics?.bounds
        val rawW = bounds?.width() ?: context.resources.displayMetrics.widthPixels
        val rawH = bounds?.height() ?: context.resources.displayMetrics.heightPixels
        val dpi = configuration.densityDpi
            .takeIf { it > 0 }
            ?: context.resources.displayMetrics.densityDpi
        Triple(minOf(rawW, rawH), maxOf(rawW, rawH), dpi)
    }
    var showCustomDialog by remember { mutableStateOf(false) }
    var touchOnOpen by remember(context) {
        mutableStateOf(FloatingPreviewPreferences.touchOnOpen(context))
    }

    val matchedPreset = VD_PRESETS.any { preset ->
        config.virtualWidth == preset.width &&
            config.virtualHeight == preset.height &&
            config.virtualDpi == preset.dpi
    }
    val isCustomSelected = !config.matchMainDisplay && !matchedPreset

    if (showCustomDialog) {
        CustomVirtualDisplayDialog(
            initialWidth = if (config.matchMainDisplay) mainShort else config.virtualWidth,
            initialHeight = if (config.matchMainDisplay) mainLong else config.virtualHeight,
            initialDpi = if (config.matchMainDisplay) mainDpi else config.virtualDpi,
            mainShort = mainShort,
            mainLong = mainLong,
            mainDpi = mainDpi,
            onDismiss = { showCustomDialog = false },
            onConfirm = { width, height, dpi ->
                showCustomDialog = false
                onChange(
                    config.copy(
                        matchMainDisplay = false,
                        virtualWidth = width,
                        virtualHeight = height,
                        virtualDpi = dpi
                    )
                )
            }
        )
    }

    SettingsCard {
        SettingsSectionHeader(
            icon = Icons.Rounded.PictureInPictureAlt,
            title = stringResource(R.string.rules_section_display_preview),
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            iconTint = MaterialTheme.colorScheme.onSecondaryContainer
        )
        Text(
            text = stringResource(R.string.rules_section_vd),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = if (config.matchMainDisplay) {
                stringResource(R.string.rule_vd_desc_native, mainShort, mainLong, mainDpi)
            } else {
                stringResource(R.string.rule_vd_desc_fixed, config.virtualWidth, config.virtualHeight, config.virtualDpi)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            FilterChip(
                selected = config.matchMainDisplay,
                onClick = { onChange(config.copy(matchMainDisplay = true)) },
                label = { Text(stringResource(R.string.vd_preset_native)) }
            )
            VD_PRESETS.forEach { preset ->
                val selected = !config.matchMainDisplay &&
                    config.virtualWidth == preset.width &&
                    config.virtualHeight == preset.height &&
                    config.virtualDpi == preset.dpi
                FilterChip(
                    selected = selected,
                    onClick = {
                        onChange(
                            config.copy(
                                matchMainDisplay = false,
                                virtualWidth = preset.width,
                                virtualHeight = preset.height,
                                virtualDpi = preset.dpi
                            )
                        )
                    },
                    label = { Text(stringResource(preset.labelRes)) }
                )
            }
            FilterChip(
                selected = isCustomSelected,
                onClick = { showCustomDialog = true },
                label = {
                    Text(
                        if (isCustomSelected) {
                            stringResource(R.string.vd_preset_custom_value, config.virtualWidth, config.virtualHeight, config.virtualDpi)
                        } else {
                            stringResource(R.string.vd_preset_custom)
                        }
                    )
                }
            )
        }
        if (!config.matchMainDisplay && config.virtualDpi != mainDpi) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.rule_vd_dpi_warning, config.virtualDpi, mainDpi),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
        }
        SettingsDivider()
        Text(
            text = stringResource(R.string.rules_section_floating),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
        RuleToggleItem(
            title = stringResource(R.string.rule_floating_touch_on_open_title),
            description = stringResource(R.string.rule_floating_touch_on_open_desc),
            checked = touchOnOpen,
            onCheckedChange = {
                FloatingPreviewPreferences.setTouchOnOpen(context, it)
                touchOnOpen = it
            }
        )
    }
}

@Composable
private fun CustomVirtualDisplayDialog(
    initialWidth: Int,
    initialHeight: Int,
    initialDpi: Int,
    mainShort: Int,
    mainLong: Int,
    mainDpi: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int, Int) -> Unit
) {
    var widthText by remember { mutableStateOf(initialWidth.toString()) }
    var heightText by remember { mutableStateOf(initialHeight.toString()) }
    var dpiText by remember { mutableStateOf(initialDpi.toString()) }
    var hasError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vd_custom_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.vd_custom_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = widthText,
                        onValueChange = {
                            widthText = it.filter(Char::isDigit)
                            hasError = false
                        },
                        label = { Text(stringResource(R.string.vd_custom_width_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = heightText,
                        onValueChange = {
                            heightText = it.filter(Char::isDigit)
                            hasError = false
                        },
                        label = { Text(stringResource(R.string.vd_custom_height_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = dpiText,
                    onValueChange = {
                        dpiText = it.filter(Char::isDigit)
                        hasError = false
                    },
                    label = { Text(stringResource(R.string.vd_custom_dpi_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                TextButton(
                    onClick = {
                        val halfW = StageConfig.sanitizeDimension(mainShort / 2, StageConfig.MIN_VIRTUAL_WIDTH, StageConfig.MAX_VIRTUAL_WIDTH)
                        val halfH = StageConfig.sanitizeDimension(mainLong / 2, StageConfig.MIN_VIRTUAL_HEIGHT, StageConfig.MAX_VIRTUAL_HEIGHT)
                        val halfDpi = (mainDpi / 2).coerceIn(StageConfig.MIN_VIRTUAL_DPI, StageConfig.MAX_VIRTUAL_DPI)
                        widthText = halfW.toString()
                        heightText = halfH.toString()
                        dpiText = halfDpi.toString()
                        hasError = false
                    }
                ) {
                    Text(stringResource(R.string.vd_custom_fill_half))
                }
                if (hasError) {
                    Text(
                        text = stringResource(
                            R.string.vd_custom_invalid_range,
                            StageConfig.MIN_VIRTUAL_WIDTH,
                            StageConfig.MAX_VIRTUAL_WIDTH,
                            StageConfig.MIN_VIRTUAL_DPI,
                            StageConfig.MAX_VIRTUAL_DPI
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val w = widthText.toIntOrNull()
                    val h = heightText.toIntOrNull()
                    val dpi = dpiText.toIntOrNull()
                    if (w == null || h == null || dpi == null ||
                        w !in StageConfig.MIN_VIRTUAL_WIDTH..StageConfig.MAX_VIRTUAL_WIDTH ||
                        h !in StageConfig.MIN_VIRTUAL_HEIGHT..StageConfig.MAX_VIRTUAL_HEIGHT ||
                        dpi !in StageConfig.MIN_VIRTUAL_DPI..StageConfig.MAX_VIRTUAL_DPI
                    ) {
                        hasError = true
                    } else {
                        onConfirm(
                            StageConfig.sanitizeDimension(w, StageConfig.MIN_VIRTUAL_WIDTH, StageConfig.MAX_VIRTUAL_WIDTH),
                            StageConfig.sanitizeDimension(h, StageConfig.MIN_VIRTUAL_HEIGHT, StageConfig.MAX_VIRTUAL_HEIGHT),
                            dpi
                        )
                    }
                }
            ) {
                Text(stringResource(R.string.dialog_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.dialog_cancel))
            }
        }
    )
}

@Composable
private fun SettingsCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    ElevatedCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
    }
}

@Composable
private fun SettingsSectionHeader(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    containerColor: Color,
    iconTint: Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(11.dp),
            color = containerColor,
            modifier = Modifier.size(36.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrEmpty()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f))
}

@Composable
private fun ValueBadge(
    text: String,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = if (active) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        }
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun RuleToggleItem(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppearanceCard() {
    val context = LocalContext.current
    val themeMode = ThemeSettings.mode
    val dynamicColor = ThemeSettings.dynamicColor
    val languageTag = ThemeSettings.languageTag

    val themeOptions = listOf(
        "system" to R.string.appearance_theme_system,
        "light" to R.string.appearance_theme_light,
        "dark" to R.string.appearance_theme_dark
    )
    val languageOptions = listOf(
        "" to R.string.appearance_lang_system,
        "zh-CN" to R.string.appearance_lang_zh,
        "en" to R.string.appearance_lang_en
    )

    SettingsCard {
        SettingsSectionHeader(
            icon = Icons.Rounded.Palette,
            title = stringResource(R.string.rules_section_appearance),
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            iconTint = MaterialTheme.colorScheme.onPrimaryContainer
        )

        Text(
            text = stringResource(R.string.appearance_theme_title),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            themeOptions.forEachIndexed { index, (value, labelRes) ->
                SegmentedButton(
                    selected = themeMode == value,
                    onClick = { ThemeSettings.setMode(context, value) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = themeOptions.size),
                    label = {
                        Text(
                            text = stringResource(labelRes),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SettingsDivider()
            RuleToggleItem(
                title = stringResource(R.string.appearance_dynamic_title),
                description = stringResource(R.string.appearance_dynamic_desc),
                checked = dynamicColor,
                onCheckedChange = { ThemeSettings.setDynamicColor(context, it) }
            )
        }

        SettingsDivider()
        Text(
            text = stringResource(R.string.appearance_language_title),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            languageOptions.forEachIndexed { index, (tag, labelRes) ->
                SegmentedButton(
                    selected = languageTag == tag,
                    onClick = {
                        if (languageTag != tag) {
                            ThemeSettings.setLanguageTag(context, tag)
                            AppLocaleHelper.applyLanguage(context, tag)
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                (context as? Activity)?.recreate()
                            }
                        }
                    },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = languageOptions.size),
                    label = {
                        Text(
                            text = stringResource(labelRes),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                )
            }
        }
    }
}

@Composable
private fun ConfigManagementCard(
    config: StageConfig,
    onImportConfig: (StageConfig) -> Unit,
    onRequestReset: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingImport by remember { mutableStateOf<ConfigBackupCodec.DecodedBackup?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val encoded = ConfigBackupCodec.encode(config, BuildConfig.VERSION_NAME)
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(encoded.toByteArray(Charsets.UTF_8))
                    } ?: error("Cannot open output stream")
                }.isSuccess
            }
            Toast.makeText(
                context,
                if (ok) R.string.msg_backup_exported else R.string.msg_backup_export_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > 512 * 1024) {
                                return@use ConfigBackupCodec.DecodeResult.Error("Backup file exceeds 512 KB")
                            }
                            out.write(buf, 0, n)
                        }
                        ConfigBackupCodec.decode(out.toString(Charsets.UTF_8.name()))
                    } ?: ConfigBackupCodec.DecodeResult.Error("Cannot open file")
                }.getOrElse { ConfigBackupCodec.DecodeResult.Error(it.message ?: "Read failed") }
            }
            when (decoded) {
                is ConfigBackupCodec.DecodeResult.Success -> pendingImport = decoded.backup
                is ConfigBackupCodec.DecodeResult.Error -> {
                    Toast.makeText(context, R.string.msg_backup_invalid, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    pendingImport?.let { backup ->
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            title = { Text(stringResource(R.string.backup_import_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.backup_import_confirm_desc,
                        backup.config.whitelistPackages.size,
                        backup.config.perAppPolicies.size
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingImport = null
                        onImportConfig(backup.config)
                        Toast.makeText(context, R.string.msg_backup_imported, Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text(stringResource(R.string.dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingImport = null }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    SettingsCard {
        SettingsSectionHeader(
            icon = Icons.Rounded.Tune,
            title = stringResource(R.string.rules_section_backup),
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            iconTint = MaterialTheme.colorScheme.onSecondaryContainer
        )
        Text(
            text = stringResource(R.string.backup_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        val btnPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledTonalButton(
                onClick = {
                    val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                    exportLauncher.launch("virtualstage-backup-$stamp.json")
                },
                contentPadding = btnPadding,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Upload,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.size(6.dp))
                Text(
                    text = stringResource(R.string.action_export_config),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            OutlinedButton(
                onClick = {
                    importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                },
                contentPadding = btnPadding,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Download,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.size(6.dp))
                Text(
                    text = stringResource(R.string.action_import_config),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        SettingsDivider()
        OutlinedButton(
            onClick = onRequestReset,
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.error
            ),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Rounded.RestartAlt,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = stringResource(R.string.action_reset_defaults),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AdbBridgeCard(
    config: StageConfig,
    status: AdbBridgeStatus,
    onChange: (StageConfig) -> Unit
) {
    val context = LocalContext.current
    var showLanWarnDialog by remember { mutableStateOf(false) }
    var portText by remember(config.adbBridgePort) { mutableStateOf(config.adbBridgePort.toString()) }
    var widthText by remember(config.adbBridgeWidth) { mutableStateOf(config.adbBridgeWidth.toString()) }
    var heightText by remember(config.adbBridgeHeight) { mutableStateOf(config.adbBridgeHeight.toString()) }
    var dpiText by remember(config.adbBridgeDpi) { mutableStateOf(config.adbBridgeDpi.toString()) }
    var customResExpanded by remember {
        mutableStateOf(
            BRIDGE_VD_PRESETS.none { it.width == config.adbBridgeWidth && it.height == config.adbBridgeHeight && it.dpi == config.adbBridgeDpi }
        )
    }

    val portNum = portText.toIntOrNull()
    val portError = portNum == null || portNum !in StageConfig.MIN_ADB_BRIDGE_PORT..StageConfig.MAX_ADB_BRIDGE_PORT
    val copiedMsg = stringResource(R.string.adb_bridge_copied)

    fun copyText(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
    }

    if (showLanWarnDialog) {
        AlertDialog(
            onDismissRequest = { showLanWarnDialog = false },
            title = { Text(stringResource(R.string.adb_bridge_lan_warn_title)) },
            text = { Text(stringResource(R.string.adb_bridge_lan_warn_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showLanWarnDialog = false
                        onChange(config.copy(adbBridgeAllowLan = true))
                    }
                ) {
                    Text(stringResource(R.string.dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showLanWarnDialog = false }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            }
        )
    }

    SettingsCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(modifier = Modifier.weight(1f)) {
                SettingsSectionHeader(
                    icon = Icons.Rounded.Terminal,
                    title = stringResource(R.string.rules_section_adb_bridge),
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            val badgeText = when {
                status.error.isNotEmpty() -> stringResource(R.string.adb_bridge_status_error)
                status.running -> stringResource(R.string.adb_bridge_status_running)
                else -> stringResource(R.string.adb_bridge_status_stopped)
            }
            ValueBadge(text = badgeText, active = status.running && status.error.isEmpty())
        }

        RuleToggleItem(
            title = stringResource(R.string.adb_bridge_enable_title),
            description = stringResource(R.string.adb_bridge_enable_desc),
            checked = config.adbBridgeEnabled,
            onCheckedChange = { onChange(config.copy(adbBridgeEnabled = it)) }
        )

        AnimatedVisibility(visible = config.adbBridgeEnabled) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsDivider()

                val activePort = if (status.running) status.port else config.adbBridgePort
                val hostLabel = if (config.adbBridgeAllowLan && status.lanIp.isNotEmpty()) {
                    status.lanIp
                } else {
                    "127.0.0.1"
                }
                val endpoint = "$hostLabel:$activePort"
                val forwardCmd = "adb forward tcp:$activePort tcp:$activePort"
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = stringResource(R.string.adb_bridge_endpoint_label),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = endpoint,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = if (status.boundDisplayId > 0) {
                                        stringResource(R.string.adb_bridge_vd_bound, status.boundDisplayId, status.activeClients)
                                    } else {
                                        stringResource(R.string.adb_bridge_vd_lazy, status.activeClients)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (status.error.isNotEmpty()) {
                            Text(
                                text = status.error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilledTonalButton(
                                onClick = { copyText("Virtual ADB", endpoint) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.adb_bridge_copy_addr),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            OutlinedButton(
                                onClick = { copyText("adb forward", forwardCmd) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.adb_bridge_copy_forward),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                        label = { Text(stringResource(R.string.adb_bridge_port_label)) },
                        supportingText = if (portError) {
                            { Text(stringResource(R.string.adb_bridge_port_invalid)) }
                        } else {
                            null
                        },
                        isError = portError,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(
                        onClick = {
                            if (portNum != null && !portError) {
                                onChange(config.copy(adbBridgePort = portNum))
                            }
                        },
                        enabled = !portError && portNum != config.adbBridgePort
                    ) {
                        Text(stringResource(R.string.adb_bridge_port_apply))
                    }
                }

                RuleToggleItem(
                    title = stringResource(R.string.adb_bridge_allow_lan_title),
                    description = stringResource(R.string.adb_bridge_allow_lan_desc),
                    checked = config.adbBridgeAllowLan,
                    onCheckedChange = { enable ->
                        if (enable) {
                            showLanWarnDialog = true
                        } else {
                            onChange(config.copy(adbBridgeAllowLan = false))
                        }
                    }
                )

                SettingsDivider()

                Text(
                    text = stringResource(R.string.adb_bridge_resolution_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BRIDGE_VD_PRESETS.forEach { preset ->
                        val selected = !customResExpanded &&
                            config.adbBridgeWidth == preset.width &&
                            config.adbBridgeHeight == preset.height &&
                            config.adbBridgeDpi == preset.dpi
                        FilterChip(
                            selected = selected,
                            onClick = {
                                customResExpanded = false
                                onChange(
                                    config.copy(
                                        adbBridgeWidth = preset.width,
                                        adbBridgeHeight = preset.height,
                                        adbBridgeDpi = preset.dpi
                                    )
                                )
                            },
                            label = { Text(stringResource(preset.labelRes)) }
                        )
                    }
                    FilterChip(
                        selected = customResExpanded,
                        onClick = { customResExpanded = !customResExpanded },
                        label = { Text(stringResource(R.string.adb_bridge_preset_custom)) }
                    )
                }

                AnimatedVisibility(visible = customResExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = widthText,
                                onValueChange = { widthText = it.filter { ch -> ch.isDigit() }.take(4) },
                                label = { Text(stringResource(R.string.vd_custom_width_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = heightText,
                                onValueChange = { heightText = it.filter { ch -> ch.isDigit() }.take(4) },
                                label = { Text(stringResource(R.string.vd_custom_height_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = dpiText,
                                onValueChange = { dpiText = it.filter { ch -> ch.isDigit() }.take(3) },
                                label = { Text(stringResource(R.string.vd_custom_dpi_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                        }
                        FilledTonalButton(
                            onClick = {
                                val w = StageConfig.sanitizeDimension(
                                    widthText.toIntOrNull() ?: config.adbBridgeWidth,
                                    StageConfig.MIN_VIRTUAL_WIDTH,
                                    StageConfig.MAX_VIRTUAL_WIDTH
                                )
                                val h = StageConfig.sanitizeDimension(
                                    heightText.toIntOrNull() ?: config.adbBridgeHeight,
                                    StageConfig.MIN_VIRTUAL_HEIGHT,
                                    StageConfig.MAX_VIRTUAL_HEIGHT
                                )
                                val d = (dpiText.toIntOrNull() ?: config.adbBridgeDpi)
                                    .coerceIn(StageConfig.MIN_VIRTUAL_DPI, StageConfig.MAX_VIRTUAL_DPI)
                                widthText = w.toString()
                                heightText = h.toString()
                                dpiText = d.toString()
                                onChange(config.copy(adbBridgeWidth = w, adbBridgeHeight = h, adbBridgeDpi = d))
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.adb_bridge_port_apply))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AboutCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checkingUpdate by remember { mutableStateOf(false) }
    var availableManifest by remember { mutableStateOf<UpdateChecker.UpdateManifest?>(null) }
    val upToDateMsg = stringResource(R.string.update_up_to_date, BuildConfig.VERSION_NAME)
    val checkFailedFmt = stringResource(R.string.update_check_failed, "__ERR__")
    val versionLabel = stringResource(R.string.about_version_label)
    val licenseLabel = stringResource(R.string.about_license_label)

    availableManifest?.let { manifest ->
        AlertDialog(
            onDismissRequest = { availableManifest = null },
            title = { Text(stringResource(R.string.update_dialog_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.update_dialog_body,
                        BuildConfig.VERSION_NAME,
                        manifest.version,
                        manifest.versionCode
                    )
                )
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { availableManifest = null }) {
                        Text(stringResource(R.string.update_action_later))
                    }
                    if (manifest.changelogUrl.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(manifest.changelogUrl)))
                                }
                            }
                        ) {
                            Text(stringResource(R.string.update_action_changelog))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        availableManifest = null
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(manifest.downloadUrl)))
                        }
                    }
                ) {
                    Text(stringResource(R.string.update_action_download))
                }
            }
        )
    }

    SettingsCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colorResource(R.color.ic_launcher_background),
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_launcher_foreground),
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(scaleX = 1.45f, scaleY = 1.45f)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = stringResource(R.string.about_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ValueBadge(
                        text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        active = true,
                        modifier = Modifier.semantics {
                            contentDescription = "$versionLabel: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
                        }
                    )
                    ValueBadge(
                        text = "GPL-3.0",
                        active = false,
                        modifier = Modifier.semantics {
                            contentDescription = "$licenseLabel: GPL-3.0"
                        }
                    )
                }
            }
        }

        Text(
            text = stringResource(R.string.about_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 18.sp
        )

        SettingsDivider()

        Surface(
            onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL)))
                }
            },
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Code,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = stringResource(R.string.about_github_title),
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                        )
                        Text(
                            text = "github.com/Linoleic/VirtualStage",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = stringResource(R.string.about_open_link_cd),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        FilledTonalButton(
            onClick = {
                if (checkingUpdate) return@FilledTonalButton
                checkingUpdate = true
                scope.launch {
                    val res = UpdateChecker.checkLatest()
                    checkingUpdate = false
                    when (res) {
                        is UpdateChecker.UpdateCheckResult.UpdateAvailable -> {
                            availableManifest = res.manifest
                        }
                        is UpdateChecker.UpdateCheckResult.UpToDate -> {
                            Toast.makeText(
                                context,
                                upToDateMsg,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        is UpdateChecker.UpdateCheckResult.Failed -> {
                            Toast.makeText(
                                context,
                                checkFailedFmt.replace("__ERR__", res.message),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            },
            enabled = !checkingUpdate,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (checkingUpdate) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.update_checking))
            } else {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.action_check_update))
            }
        }
    }
}
