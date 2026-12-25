package com.virtualstage.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.virtualstage.R
import com.virtualstage.daemon.DaemonClient
import com.virtualstage.daemon.ShizukuBridge
import com.virtualstage.model.BackendMode
import com.virtualstage.model.DaemonStatus
import com.virtualstage.model.RuntimeMode
import com.virtualstage.model.StageBeacon
import com.virtualstage.model.StageConfig
import com.virtualstage.model.StageConstants
import com.virtualstage.model.StageSessionRecord
import com.virtualstage.util.DiagnosticReportCollector
import com.virtualstage.util.SuHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MainUiState(
    val lsposedActive: Boolean = false,
    val rootAvailable: Boolean? = null,
    val shizukuAvailable: Boolean = false,
    val shizukuPermissionGranted: Boolean = false,
    val shizukuBound: Boolean = false,
    val shizukuVersion: Int = -1,
    val activeRuntimeMode: RuntimeMode = RuntimeMode.NONE,
    val beacon: StageBeacon? = null,
    val daemonStatus: DaemonStatus = DaemonStatus(),
    val sessionHistory: List<StageSessionRecord> = emptyList(),
    val config: StageConfig = StageConfig(),
    val installedApps: List<AppEntry> = emptyList(),
    val homePackages: Set<String> = emptySet(),
    val isLoadingApps: Boolean = true,
    val isStartingDaemon: Boolean = false,
    val blackoutCountdownSec: Int = 0,
    val diagnosticLogs: String = "",
    val isLoadingDiagnostics: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(
        MainUiState(
            lsposedActive = SuHelper.isModuleActiveInLSPosed(),
            config = DaemonClient.readConfig(application)
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val toastChannel = Channel<Int>(Channel.BUFFERED)
    val toastEvents: Flow<Int> = toastChannel.receiveAsFlow()
    private var lastHistoryCount = -1

    init {
        viewModelScope.launch {
            ShizukuBridge.status.collect { snap ->
                _uiState.update {
                    it.copy(
                        shizukuAvailable = snap.binderAlive,
                        shizukuPermissionGranted = snap.permissionGranted,
                        shizukuBound = snap.serviceBound,
                        shizukuVersion = snap.shizukuVersion
                    )
                }
            }
        }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val (homes, apps) = withContext(Dispatchers.IO) {
                val h = AppMetadataCache.loadHomePackages(app.packageManager)
                val a = AppMetadataCache.loadInstalledApps(app.packageManager, app.packageName)
                h to a
            }
            _uiState.update {
                it.copy(
                    homePackages = homes,
                    installedApps = apps,
                    isLoadingApps = false
                )
            }
        }
    }

    fun triggerRefresh() {
        viewModelScope.launch {
            refreshAll()
        }
    }

    fun loadDiagnosticLogs() {
        if (_uiState.value.isLoadingDiagnostics) return
        _uiState.update { it.copy(isLoadingDiagnostics = true) }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val report = withContext(Dispatchers.IO) {
                DiagnosticReportCollector.collect(app)
            }
            _uiState.update {
                it.copy(
                    diagnosticLogs = report,
                    isLoadingDiagnostics = false
                )
            }
        }
    }

    suspend fun refreshAll() {
        val app = getApplication<Application>()
        val shizukuOnly = com.virtualstage.BuildConfig.SHIZUKU_ONLY
        val needRootCheck = !shizukuOnly && _uiState.value.rootAvailable == null
        val currentModePref = if (shizukuOnly) BackendMode.SHIZUKU else _uiState.value.config.backendMode
        val snapshot = withContext(Dispatchers.IO) {
            val ls = if (shizukuOnly) false else SuHelper.isModuleActiveInLSPosed()
            val rt = when {
                shizukuOnly -> false
                needRootCheck -> SuHelper.isRootAvailable()
                else -> _uiState.value.rootAvailable
            }
            val sz = ShizukuBridge.refreshStatus()
            val effectiveRoot = rt == true
            val shouldBindShizuku = (currentModePref == BackendMode.SHIZUKU || (currentModePref == BackendMode.AUTO && !effectiveRoot)) &&
                sz.binderAlive && sz.permissionGranted && !sz.serviceBound
            if (shouldBindShizuku) {
                ShizukuBridge.ensureBound(timeoutMs = 3500L)
            }
            val bc = DaemonClient.readBeacon(app)
            val st = DaemonClient.queryStatus()
            val runtimeMode = when {
                st.connected && st.mode.equals("shizuku", ignoreCase = true) -> RuntimeMode.SHIZUKU
                currentModePref == BackendMode.SHIZUKU && ShizukuBridge.isBound() -> RuntimeMode.SHIZUKU
                effectiveRoot && (ls || bc != null) -> RuntimeMode.ROOT_LSPOSED
                effectiveRoot -> RuntimeMode.ROOT_ONLY
                ShizukuBridge.isBound() -> RuntimeMode.SHIZUKU
                else -> RuntimeMode.NONE
            }
            val hist = if (st.connected && (lastHistoryCount != st.sessionHistoryCount || lastHistoryCount < 0)) {
                lastHistoryCount = st.sessionHistoryCount
                DaemonClient.fetchSessionHistory()
            } else {
                null
            }
            RefreshSnapshot(ls, rt, ShizukuBridge.refreshStatus(), runtimeMode, bc, st, hist)
        }
        _uiState.update { prev ->
            prev.copy(
                lsposedActive = snapshot.lsposedActive,
                rootAvailable = snapshot.rootAvailable ?: prev.rootAvailable,
                shizukuAvailable = snapshot.shizuku.binderAlive,
                shizukuPermissionGranted = snapshot.shizuku.permissionGranted,
                shizukuBound = snapshot.shizuku.serviceBound,
                shizukuVersion = snapshot.shizuku.shizukuVersion,
                activeRuntimeMode = snapshot.runtimeMode,
                beacon = snapshot.beacon,
                daemonStatus = snapshot.status,
                sessionHistory = snapshot.history ?: prev.sessionHistory
            )
        }
        if (snapshot.status.connected) {
            if (_uiState.value.config.persistentStageNotification) {
                com.virtualstage.receiver.StageNotificationHelper.syncStagedNotifications(app, snapshot.status)
            } else {
                com.virtualstage.receiver.StageNotificationHelper.cancelAllStagedNotifications(app)
            }
        }
    }

    fun requestShizukuPermission() {
        val ok = ShizukuBridge.requestPermission()
        if (!ok) {
            emitToast(R.string.shizuku_not_running)
        }
    }

    fun startDaemon() {
        if (_uiState.value.isStartingDaemon) return
        _uiState.update { it.copy(isStartingDaemon = true) }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val started = withContext(Dispatchers.IO) {
                DaemonClient.ensureDaemonRunning(app)
            }
            _uiState.update { it.copy(isStartingDaemon = false) }
            emitToast(if (started) R.string.msg_daemon_started else R.string.msg_daemon_failed)
            refreshAll()
        }
    }

    fun ensureVd() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                DaemonClient.ensureDaemonRunning(app)
                DaemonClient.sendCommand("ENSURE_VD")
            }
            emitToast(R.string.msg_vd_created)
            refreshAll()
        }
    }

    fun releaseVd() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                DaemonClient.sendCommand("RELEASE_VD")
            }
            emitToast(R.string.msg_vd_released)
            refreshAll()
        }
    }

    fun testBlackout5s() {
        if (_uiState.value.blackoutCountdownSec != 0) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            DaemonClient.sendBlackoutBroadcast(app, StageConstants.ACTION_BLACKOUT_ON, "test_5s")
            emitToast(R.string.msg_blackout_5s_start)
            try {
                for (sec in 5 downTo 1) {
                    _uiState.update { it.copy(blackoutCountdownSec = sec) }
                    delay(1000L)
                }
            } finally {
                withContext(NonCancellable) {
                    DaemonClient.sendBlackoutBroadcast(app, StageConstants.ACTION_BLACKOUT_OFF, "test_5s_done")
                    _uiState.update { it.copy(blackoutCountdownSec = 0) }
                }
            }
            emitToast(R.string.msg_blackout_5s_done)
            refreshAll()
        }
    }

    fun toggleBlackout() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            DaemonClient.sendBlackoutBroadcast(app, StageConstants.ACTION_BLACKOUT_TOGGLE, "ui_toggle")
            emitToast(R.string.msg_blackout_toggled)
            delay(250L)
            refreshAll()
        }
    }

    fun exitBlackout() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            DaemonClient.sendBlackoutBroadcast(app, StageConstants.ACTION_BLACKOUT_OFF, "ui_exit")
            delay(200L)
            refreshAll()
        }
    }

    fun stageTask(taskId: Int) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                DaemonClient.ensureDaemonRunning(app)
                DaemonClient.sendCommand("STAGE_TASK $taskId")
            }
            emitToast(R.string.msg_task_staged)
            refreshAll()
        }
    }

    fun unstageTask(taskId: Int, bringToFront: Boolean = false) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val cmd = if (bringToFront) "UNSTAGE $taskId" else "UNSTAGE_BG $taskId"
                DaemonClient.sendCommand(cmd)
            }
            emitToast(R.string.msg_task_unstaged)
            refreshAll()
        }
    }

    fun unstageAll() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                DaemonClient.sendCommand("UNSTAGE_ALL")
            }
            emitToast(R.string.msg_all_unstaged)
            refreshAll()
        }
    }

    fun toggleTaskMute(taskId: Int, muted: Boolean) {
        viewModelScope.launch {
            val status = withContext(Dispatchers.IO) {
                DaemonClient.setTaskMuted(taskId, muted)
            }
            if (status != null && status.connected) {
                _uiState.update { it.copy(daemonStatus = status) }
                emitToast(if (muted) R.string.msg_task_muted else R.string.msg_task_unmuted)
            }
            refreshAll()
        }
    }

    fun clearSessionHistory() {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                DaemonClient.clearSessionHistory()
            }
            if (ok) {
                lastHistoryCount = 0
                _uiState.update { it.copy(sessionHistory = emptyList()) }
                emitToast(R.string.msg_history_cleared)
            }
            refreshAll()
        }
    }

    fun togglePackage(pkg: String, enable: Boolean) {
        val current = _uiState.value.config
        val next = current.whitelistPackages.toMutableSet()
        if (enable) next.add(pkg) else next.remove(pkg)
        updateConfig(current.copy(whitelistPackages = next))
    }

    fun clearWhitelist() {
        updateConfig(_uiState.value.config.copy(whitelistPackages = emptySet()))
    }

    fun updateAppPolicy(
        pkg: String,
        policy: com.virtualstage.model.AppStagePolicy?,
        enableWhitelist: Boolean? = null
    ) {
        val current = _uiState.value.config
        val nextPolicies = current.perAppPolicies.toMutableMap()
        if (policy == null || policy.isDefault()) {
            nextPolicies.remove(pkg)
        } else {
            nextPolicies[pkg] = policy
        }
        val nextWhitelist = when (enableWhitelist) {
            true -> current.whitelistPackages + pkg
            false -> current.whitelistPackages - pkg
            null -> current.whitelistPackages
        }
        updateConfig(current.copy(whitelistPackages = nextWhitelist, perAppPolicies = nextPolicies))
    }

    fun updateConfig(newCfg: StageConfig, @StringRes feedbackRes: Int = R.string.msg_config_saved) {
        val prevMode = _uiState.value.config.backendMode
        val rootOk = _uiState.value.rootAvailable == true
        _uiState.update { it.copy(config = newCfg) }
        val app = getApplication<Application>()
        if (!newCfg.persistentStageNotification) {
            com.virtualstage.receiver.StageNotificationHelper.cancelAllStagedNotifications(app)
        }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val saved = DaemonClient.saveConfig(app, newCfg)
                if (prevMode != newCfg.backendMode) {
                    DaemonClient.cleanupUnusedBackend(newCfg.backendMode, rootOk)
                }
                saved
            }
            emitToast(if (ok) feedbackRes else R.string.msg_config_failed)
            refreshAll()
        }
    }

    fun resetRules() {
        val current = _uiState.value.config
        updateConfig(
            StageConfig(
                whitelistPackages = current.whitelistPackages,
                perAppPolicies = current.perAppPolicies
            ),
            feedbackRes = R.string.msg_rules_reset
        )
    }

    private fun emitToast(@StringRes resId: Int) {
        toastChannel.trySend(resId)
    }

    private data class RefreshSnapshot(
        val lsposedActive: Boolean,
        val rootAvailable: Boolean?,
        val shizuku: com.virtualstage.daemon.ShizukuStatusSnapshot,
        val runtimeMode: RuntimeMode,
        val beacon: StageBeacon?,
        val status: DaemonStatus,
        val history: List<StageSessionRecord>?
    )
}
