package com.virtualstage.hook

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.virtualstage.BuildConfig
import com.virtualstage.model.DaemonLoopbackAuth
import com.virtualstage.model.MutedAppEntry
import com.virtualstage.model.StageConfig
import com.virtualstage.model.StageConstants
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class VirtualStageModule : XposedModule() {

    private var blackoutController: DisplayBlackoutController? = null
    private var sysClassLoader: ClassLoader? = null

    @Volatile private var powerKeyHooked = false
    @Volatile private var goToSleepHooked = false
    @Volatile private var preferDaemonLoopback = false
    @Volatile private var loggedLoopbackFallback = false
    @Volatile private var freezerHooked = false
    @Volatile private var audioFocusHooked = false
    @Volatile private var oemHooksCount = 0
    @Volatile private var lockScreenHooksCount = 0
    @Volatile private var topDisplay0Package = ""
    @Volatile private var prevDisplay0Package = ""
    @Volatile private var topDisplay0TaskId = -1
    @Volatile private var prevDisplay0TaskId = -1
    @Volatile private var stagedCount = 0

    @Volatile private var stagedUids: Set<Int> = emptySet()
    @Volatile private var mutedUids: Set<Int> = emptySet()
    @Volatile private var hasMutedSettingSynced = false
    @Volatile private var stagedPackages: Set<String> = emptySet()
    private val companionExemptions = CompanionExemptionRegistry()
    private val stagedTaskDisplays = ConcurrentHashMap<Int, Int>()
    private val stagedTaskPackages = ConcurrentHashMap<Int, String>()
    private val topTaskLock = Any()
    private val phantomDisplayToGroup = ConcurrentHashMap<Int, Int>()
    private val receiverRegistered = AtomicBoolean(false)
    private val taskListenerRegistered = AtomicBoolean(false)
    private val displayListenerRegistered = AtomicBoolean(false)
    private val selfHooked = AtomicBoolean(false)

    @Volatile private var cachedConfig = StageConfig()
    @Volatile private var whitelistUids: Set<Int> = emptySet()
    @Volatile private var whitelistAppIds: Set<Int> = emptySet()
    @Volatile private var resolvedWhitelistPackages: Set<String> = emptySet()
    @Volatile private var lastWhitelistResolveMs: Long = 0L

    @Volatile private var procUidField: Field? = null
    @Volatile private var procInfoField: Field? = null
    @Volatile private var appInfoPkgField: Field? = null

    private val returnedTaskCooldowns = ConcurrentHashMap<Int, Long>()
    private val autoStageGuardDeadlines = ConcurrentHashMap<Int, Long>()
    private val pendingAutoStageLock = Any()
    private var pendingAutoStageTaskId: Int = -1
    private var pendingAutoStageFuture: ScheduledFuture<*>? = null
    private val pendingReapLock = Any()
    private val pendingReapSeq = AtomicLong(0L)
    private val pendingReaps = HashMap<Int, Pair<Long, ScheduledFuture<*>>>()
    private val transitionControllerResolved = AtomicBoolean(false)
    @Volatile private var transitionControllerObj: Any? = null
    @Volatile private var tcInTransitionMethod: Method? = null
    @Volatile private var tcIsCollectingMethod: Method? = null
    @Volatile private var tcIsPlayingMethod: Method? = null
    @Volatile private var wmGlobalLockObj: Any? = null
    @Volatile private var rootWindowContainerObj: Any? = null
    @Volatile private var rwcAnyTaskForIdMethod: Method? = null
    @Volatile private var taskTopRunningActivityMethod: Method? = null
    @Volatile private var arGetStateMethod: Method? = null
    @Volatile private var taskSupervisorStoppingField: Field? = null
    @Volatile private var taskSupervisorObj: Any? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        super.onModuleLoaded(param)
        if (param.isSystemServer) {
            log(
                Log.INFO,
                StageConstants.HOOK_TAG,
                "Loaded in system_server via $frameworkName $frameworkVersion (api=$apiVersion)"
            )
        }
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        super.onPackageLoaded(param)
        if (param.isFirstPackage && param.packageName == BuildConfig.APPLICATION_ID && selfHooked.compareAndSet(false, true)) {
            if (!hookSelfActive(param.defaultClassLoader, "onPackageLoaded")) {
                selfHooked.set(false)
            }
        }
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        super.onSystemServerStarting(param)
        val cl = param.classLoader
        sysClassLoader = cl
        log(Log.INFO, StageConstants.HOOK_TAG, "VirtualStage initializing inside system_server (build=${BuildConfig.HOOK_BUILD_ID})")

        blackoutController = DisplayBlackoutController(this, cl) { _, _ ->
            publishCurrentBeacon("blackout_changed")
        }

        installPowerKeyHook(cl)
        installGoToSleepHook(cl)
        installFreezerHook(cl)
        audioFocusHooked = AudioFocusHooks.install(this, cl) { uid, _ ->
            AudioFocusHooks.shouldBlockFocus(
                callingUid = uid,
                stagedUids = stagedUids,
                mutedUids = mutedUids,
                globalMuteEnabled = cachedConfig.muteStagedApps,
                hasMutedSettingSynced = hasMutedSettingSynced
            )
        }
        val hyperOsHooks = HyperOsKeepAliveHooks.install(this, cl, ::isUidExempt, ::shouldExemptProcessFromFreeze)
        val colorOsHooks = ColorOsKeepAliveHooks.install(this, cl, ::isUidExempt, ::isPackageExempt)
        oemHooksCount = hyperOsHooks + colorOsHooks
        if (oemHooksCount == 0) {
            OemFreezerProbe.probeAndLog(this, cl)
        }
        lockScreenHooksCount = LockScreenKeepAliveHooks.install(
            xposed = this,
            cl = cl,
            isLockKeepAliveEnabled = { cachedConfig.lockScreenKeepAlive },
            isPhantomDisplay = ::isPhantomDisplayActive,
            isPhantomGroup = ::isPhantomGroupActive,
            isUidExempt = ::isUidExempt,
            isPackageExempt = ::isPackageExempt
        )
        TaskReturnHooks.install(
            xposed = this,
            cl = cl,
            hasPhantomDisplays = { phantomDisplayToGroup.isNotEmpty() },
            isPhantomDisplay = ::isPhantomDisplayActive,
            lookupCachedTaskDisplay = { taskId -> stagedTaskDisplays[taskId] ?: -1 },
            lookupStagedTaskByPackage = { pkg ->
                stagedTaskPackages.entries.firstOrNull { it.value == pkg }?.key ?: -1
            },
            isStagedUid = { uid -> uid in stagedUids },
            isShellTransitionActive = ::isShellTransitionActive,
            onTaskReturned = ::onTaskReturnedToDisplay0
        )
        TaskRelaunchGuardHooks.install(
            xposed = this,
            cl = cl,
            hasPhantomDisplays = { phantomDisplayToGroup.isNotEmpty() },
            isPhantomDisplay = ::isPhantomDisplayActive,
            probePhantomDisplay = ::isPhantomDisplayOrProbe,
            lookupCachedTaskDisplay = { taskId -> stagedTaskDisplays[taskId] ?: -1 },
            isShellTransitionActive = ::isShellTransitionActive,
            onTaskReturningToDisplay0 = ::markTaskReturnedCooldown,
            isAutoStagePending = ::isAutoStagePending,
            onTaskStaged = ::onTaskStagedToPhantomDisplay
        )
        startWatchdog()
    }

    private fun hookSelfActive(cl: ClassLoader?, source: String): Boolean {
        return try {
            val helper = if (cl != null) {
                Class.forName("com.virtualstage.util.SuHelper", false, cl)
            } else {
                Class.forName("com.virtualstage.util.SuHelper")
            }
            val method = helper.getDeclaredMethod("isModuleActiveInLSPosed")
            deoptimize(method)
            hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { true }
            log(Log.INFO, StageConstants.HOOK_TAG, "Hooked SuHelper.isModuleActiveInLSPosed in $source")
            true
        } catch (t: Throwable) {
            log(Log.WARN, StageConstants.HOOK_TAG, "Failed to hook SuHelper in $source: ${t.message}")
            false
        }
    }

    private fun installPowerKeyHook(cl: ClassLoader) {
        try {
            val pwmClass = Class.forName("com.android.server.policy.PhoneWindowManager", false, cl)
            val method = pwmClass.declaredMethods.firstOrNull {
                it.name == "sleepDefaultDisplayFromPowerButton" && it.parameterTypes.size == 2
            } ?: return
            method.isAccessible = true
            deoptimize(method)
            hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                val ctrl = blackoutController
                if (ctrl != null) {
                    refreshRuntimeState()
                    if (ctrl.isBlackoutActive()) {
                        ctrl.setBlackout(false, cachedConfig.blackoutTimeoutMinutes, "power_key_exit")
                        return@intercept false
                    }
                    val cfg = cachedConfig
                    if (cfg.powerKeyStageAndLock && cfg.lockScreenKeepAlive) {
                        if (topDisplay0TaskId > 0 && topDisplay0Package in cfg.whitelistPackages) {
                            sendDaemonSocketCommand("STAGE_TASK $topDisplay0TaskId", timeoutMs = 800)
                            refreshTaskStateSnapshot()
                            syncPhantomDisplays()
                            publishCurrentBeacon("power_key_stage_lock")
                        }
                        return@intercept chain.proceed()
                    }
                    if (shouldTriggerBlackoutOnSleep()) {
                        if (ctrl.setBlackout(true, cfg.blackoutTimeoutMinutes, "power_key_enter")) {
                            return@intercept false
                        }
                    }
                }
                chain.proceed()
            }
            powerKeyHooked = true
            log(Log.INFO, StageConstants.HOOK_TAG, "Hooked PhoneWindowManager.sleepDefaultDisplayFromPowerButton")
        } catch (t: Throwable) {
            log(Log.WARN, StageConstants.HOOK_TAG, "PhoneWindowManager hook failed: ${t.message}")
        }
    }

    private fun installGoToSleepHook(cl: ClassLoader) {
        try {
            val pmsClass = Class.forName("com.android.server.power.PowerManagerService", false, cl)
            val method = pmsClass.declaredMethods.firstOrNull {
                it.name == "goToSleepInternal" && it.parameterTypes.size == 4
            } ?: return
            method.isAccessible = true
            deoptimize(method)
            hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                val ctrl = blackoutController
                if (ctrl != null && ctrl.isBlackoutActive()) {
                    val reason = (chain.args.getOrNull(2) as? Number)?.toInt() ?: -1
                    // Reason 4 = GO_TO_SLEEP_REASON_POWER_BUTTON, 2 = TIMEOUT; keep panel dark without deep sleep.
                    if (reason == 2 || reason == 4) {
                        log(Log.INFO, StageConstants.HOOK_TAG, "Suppressed goToSleepInternal(reason=$reason) while blackout active")
                        return@intercept null
                    }
                }
                chain.proceed()
            }
            goToSleepHooked = true
            log(Log.INFO, StageConstants.HOOK_TAG, "Hooked PowerManagerService.goToSleepInternal")
        } catch (t: Throwable) {
            log(Log.WARN, StageConstants.HOOK_TAG, "PowerManagerService.goToSleepInternal hook failed: ${t.message}")
        }
    }

    private fun installFreezerHook(cl: ClassLoader) {
        try {
            val caoClass = Class.forName("com.android.server.am.CachedAppOptimizer", false, cl)
            val method = caoClass.declaredMethods.firstOrNull {
                it.name == "freezeAppAsyncInternalLSP" && it.parameterTypes.size == 3
            } ?: caoClass.declaredMethods.firstOrNull {
                it.name == "freezeAppAsyncLSP" && it.parameterTypes.size == 2
            } ?: return
            method.isAccessible = true
            deoptimize(method)
            hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                val proc = chain.args.firstOrNull()
                if (proc != null && shouldExemptProcessFromFreeze(proc)) {
                    return@intercept null
                }
                chain.proceed()
            }
            freezerHooked = true
            log(Log.INFO, StageConstants.HOOK_TAG, "Hooked CachedAppOptimizer.${method.name}")
        } catch (t: Throwable) {
            log(Log.WARN, StageConstants.HOOK_TAG, "CachedAppOptimizer hook failed: ${t.message}")
        }
    }

    private fun isUidExempt(uid: Int): Boolean {
        if (companionExemptions.isUidExempt(uid)) return true
        return HookExemptionPolicy.isUidExempt(
            uid = uid,
            stagedUids = stagedUids,
            blackoutActive = blackoutController?.isBlackoutActive() == true,
            whitelistUids = whitelistUids,
            whitelistAppIds = whitelistAppIds
        )
    }

    private fun shouldExemptProcessFromFreeze(proc: Any): Boolean {
        return try {
            val uidField = procUidField ?: proc.javaClass.getField("uid").also { procUidField = it }
            val uid = uidField.getInt(proc)
            if (isUidExempt(uid)) return true
            if (blackoutController?.isBlackoutActive() == true) {
                val infoField = procInfoField ?: proc.javaClass.getField("info").also { procInfoField = it }
                val info = infoField.get(proc)
                if (info != null) {
                    val pkgField = appInfoPkgField ?: info.javaClass.getField("packageName").also { appInfoPkgField = it }
                    val pkg = pkgField.get(info) as? String
                    if (pkg != null && pkg in cachedConfig.whitelistPackages) return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun isPackageExempt(pkg: String): Boolean {
        if (pkg in stagedPackages || companionExemptions.isPackageExempt(pkg)) return true
        if (blackoutController?.isBlackoutActive() == true && pkg in cachedConfig.whitelistPackages) return true
        return false
    }

    private fun isPhantomDisplayActive(displayId: Int): Boolean {
        return HookExemptionPolicy.isPhantomDisplay(displayId, phantomDisplayToGroup.keys)
    }

    private fun isPhantomDisplayOrProbe(displayId: Int): Boolean {
        if (displayId <= 0) return false
        if (HookExemptionPolicy.isPhantomDisplay(displayId, phantomDisplayToGroup.keys)) return true
        return runCatching {
            val dm = SystemServerEnv.systemContext()?.getSystemService(DisplayManager::class.java) ?: return false
            val d = dm.getDisplay(displayId)
            if (d != null && d.name?.startsWith("VirtualStage-") == true) {
                phantomDisplayToGroup[displayId] = readDisplayGroupId(d)
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    private fun isPhantomGroupActive(groupId: Int): Boolean {
        if (groupId <= 0) return false
        return phantomDisplayToGroup.containsValue(groupId)
    }

    private fun shouldTriggerBlackoutOnSleep(): Boolean {
        val cfg = cachedConfig
        if (cfg.powerKeyBlackoutOnStaged && stagedCount > 0) return true
        if (cfg.powerKeyBlackoutOnWhitelistFront && topDisplay0Package in cfg.whitelistPackages) return true
        return false
    }

    private fun refreshRuntimeState(forceWhitelistRefresh: Boolean = false) {
        cachedConfig = SystemServerEnv.readConfig(null)
        val mutedRaw = SystemServerEnv.readMutedAppsRaw(null)
        hasMutedSettingSynced = !mutedRaw.isNullOrEmpty()
        mutedUids = MutedAppEntry.parseUids(mutedRaw)
        syncWhitelistUids(force = forceWhitelistRefresh)
        refreshTaskStateSnapshot()
    }

    private fun syncWhitelistUids(force: Boolean = false) {
        val pkgs = cachedConfig.whitelistPackages
        val now = System.currentTimeMillis()
        if (!force && pkgs == resolvedWhitelistPackages && (pkgs.isEmpty() || now - lastWhitelistResolveMs < 60_000L)) {
            return
        }
        if (pkgs.isEmpty()) {
            whitelistUids = emptySet()
            whitelistAppIds = emptySet()
            resolvedWhitelistPackages = emptySet()
            lastWhitelistResolveMs = now
            return
        }
        val pm = SystemServerEnv.systemContext()?.packageManager ?: return
        val newUids = HashSet<Int>(pkgs.size)
        val newAppIds = HashSet<Int>(pkgs.size)
        for (pkg in pkgs) {
            val uid = runCatching { pm.getPackageUid(pkg, 0) }.getOrNull()
                ?: runCatching { pm.getPackageUid(pkg, 0x00400000 /* MATCH_ANY_USER */) }.getOrNull()
            if (uid != null && uid > 0) {
                newUids.add(uid)
                if (uid >= HookExemptionPolicy.FIRST_APPLICATION_UID) {
                    newAppIds.add(uid % HookExemptionPolicy.PER_USER_RANGE)
                }
            }
        }
        whitelistUids = newUids
        whitelistAppIds = newAppIds
        resolvedWhitelistPackages = pkgs
        lastWhitelistResolveMs = now
    }

    private fun refreshTaskStateSnapshot() {
        try {
            syncPhantomDisplays()
            val phantomIds = phantomDisplayToGroup.keys.toHashSet()
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) ?: return
            val getAll = atm.javaClass.getMethod("getAllRootTaskInfos")
            val all = getAll.invoke(atm) as? List<*> ?: return

            var newTopD0 = ""
            var newTopD0TaskId = -1
            var newStagedCount = 0
            val newStagedUids = HashSet<Int>()
            val newStagedPackages = HashSet<String>()
            val newStagedTaskDisplays = HashMap<Int, Int>()
            val newStagedTaskPackages = HashMap<Int, String>()
            val ctx = SystemServerEnv.systemContext()
            val pm = ctx?.packageManager

            for (obj in all) {
                if (obj == null) continue
                val cls = obj.javaClass
                val taskId = cls.getField("taskId").getInt(obj)
                val dId = cls.getField("displayId").getInt(obj)
                val visible = cls.getField("visible").getBoolean(obj)
                val top = cls.getField("topActivity").get(obj) ?: continue
                val pkg = top.javaClass.getMethod("getPackageName").invoke(top) as? String ?: continue
                if (dId == 0 && visible && newTopD0.isEmpty()) {
                    newTopD0 = pkg
                    newTopD0TaskId = taskId
                } else if (HookExemptionPolicy.isPhantomDisplay(dId, phantomIds)) {
                    newStagedCount++
                    newStagedPackages.add(pkg)
                    newStagedTaskDisplays[taskId] = dId
                    newStagedTaskPackages[taskId] = pkg
                    if (pm != null) {
                        val userId = runCatching { cls.getField("userId").getInt(obj) }.getOrDefault(0)
                        val uid = runCatching {
                            pm.javaClass.getMethod("getPackageUidAsUser", String::class.java, Int::class.javaPrimitiveType)
                                .invoke(pm, pkg, userId) as? Int
                        }.getOrNull() ?: runCatching { pm.getPackageUid(pkg, 0) }.getOrNull()
                        uid?.let { newStagedUids.add(it) }
                    }
                }
            }

            var leftTaskId = -1
            var leftPkg = ""
            var enteredPkg = ""
            var enteredTaskId = -1
            synchronized(topTaskLock) {
                if (newTopD0.isNotEmpty() && newTopD0TaskId > 0 && newTopD0TaskId != topDisplay0TaskId) {
                    prevDisplay0Package = topDisplay0Package
                    prevDisplay0TaskId = topDisplay0TaskId
                    topDisplay0Package = newTopD0
                    topDisplay0TaskId = newTopD0TaskId
                    leftTaskId = prevDisplay0TaskId
                    leftPkg = prevDisplay0Package
                    enteredPkg = newTopD0
                    enteredTaskId = newTopD0TaskId
                }
            }
            if (enteredTaskId > 0) {
                cancelPendingAutoStageIfTask(enteredTaskId)
                handleAutoStageOnLeave(leftTaskId, leftPkg, enteredPkg)
            }
            stagedCount = newStagedCount
            stagedUids = newStagedUids
            stagedPackages = newStagedPackages
            companionExemptions.sync(newStagedCount > 0, pm)
            stagedTaskDisplays.keys.retainAll(newStagedTaskDisplays.keys)
            stagedTaskDisplays.putAll(newStagedTaskDisplays)
            stagedTaskPackages.keys.retainAll(newStagedTaskPackages.keys)
            stagedTaskPackages.putAll(newStagedTaskPackages)
        } catch (_: Throwable) {
        }
    }

    private fun onTaskReturnedToDisplay0(taskId: Int, reason: String) {
        markTaskReturnedCooldown(taskId)
        stagedTaskDisplays.remove(taskId)
        val returnedPkg = stagedTaskPackages.remove(taskId)
        if (taskId > 0 && !returnedPkg.isNullOrEmpty()) {
            synchronized(topTaskLock) {
                prevDisplay0Package = topDisplay0Package
                prevDisplay0TaskId = topDisplay0TaskId
                topDisplay0Package = returnedPkg
                topDisplay0TaskId = taskId
            }
        }
        refreshScheduler.request("returned_$reason")
        scheduleDeferredReap(taskId, reason)
    }

    private fun isAutoStagePending(taskId: Int): Boolean {
        if (taskId <= 0) return false
        val deadline = autoStageGuardDeadlines[taskId] ?: return false
        if (SystemClock.uptimeMillis() <= deadline) {
            return true
        }
        autoStageGuardDeadlines.remove(taskId, deadline)
        return false
    }

    private fun onTaskStagedToPhantomDisplay(taskId: Int, displayId: Int, pkg: String?) {
        autoStageGuardDeadlines.remove(taskId)
        cancelPendingReap(taskId)
        if (taskId > 0 && displayId > 0) {
            stagedTaskDisplays[taskId] = displayId
            if (!pkg.isNullOrEmpty()) {
                stagedTaskPackages[taskId] = pkg
            }
        }
    }

    private fun cancelPendingReap(taskId: Int) {
        if (taskId <= 0) return
        val cancelled = synchronized(pendingReapLock) {
            pendingReaps.remove(taskId)?.second
        }
        cancelled?.cancel(false)
    }

    private fun scheduleDeferredReap(taskId: Int, reason: String) {
        if (taskId <= 0) return
        val token = pendingReapSeq.incrementAndGet()
        val scheduledAtUptime = SystemClock.uptimeMillis()
        val previous = synchronized(pendingReapLock) {
            val prev = pendingReaps.remove(taskId)?.second
            val future = stateExecutor.schedule(
                { evaluateAndRunDeferredReap(taskId, reason, token, scheduledAtUptime) },
                DeferredReapPolicy.INITIAL_DELAY_MS,
                TimeUnit.MILLISECONDS
            )
            pendingReaps[taskId] = token to future
            prev
        }
        previous?.cancel(false)
    }

    private fun evaluateAndRunDeferredReap(
        taskId: Int,
        reason: String,
        token: Long,
        scheduledAtUptime: Long
    ) {
        synchronized(pendingReapLock) {
            if (pendingReaps[taskId]?.first != token) return
        }
        val elapsedMs = SystemClock.uptimeMillis() - scheduledAtUptime
        val transitionActive = isShellTransitionActive()
        when (DeferredReapPolicy.evaluateReadiness(transitionActive, elapsedMs)) {
            ReapReadiness.WAIT_TRANSITION -> {
                synchronized(pendingReapLock) {
                    if (pendingReaps[taskId]?.first == token) {
                        val future = stateExecutor.schedule(
                            { evaluateAndRunDeferredReap(taskId, reason, token, scheduledAtUptime) },
                            DeferredReapPolicy.POLL_INTERVAL_MS,
                            TimeUnit.MILLISECONDS
                        )
                        pendingReaps[taskId] = token to future
                    }
                }
            }
            ReapReadiness.REAP_NOW -> {
                val shouldRun = synchronized(pendingReapLock) {
                    if (pendingReaps[taskId]?.first == token) {
                        pendingReaps.remove(taskId)
                        true
                    } else {
                        false
                    }
                }
                if (!shouldRun) return
                log(
                    Log.INFO,
                    StageConstants.HOOK_TAG,
                    "[TaskReturn] Reaping returned task #$taskId after ${elapsedMs}ms (reason=$reason, transition=$transitionActive)"
                )
                daemonIpcExecutor.execute {
                    sendDaemonSocketCommand("REAP $taskId", timeoutMs = 600)
                    stateExecutor.execute {
                        syncPhantomDisplays()
                        refreshTaskStateSnapshot()
                        publishCurrentBeacon("reaped_$reason")
                    }
                }
            }
        }
    }

    private fun markTaskReturnedCooldown(taskId: Int) {
        if (taskId <= 0) return
        autoStageGuardDeadlines.remove(taskId)
        returnedTaskCooldowns[taskId] = SystemClock.uptimeMillis() + AutoStageLeavePolicy.RETURN_COOLDOWN_MS
        cancelPendingAutoStageIfTask(taskId)
    }

    private fun cancelPendingAutoStageIfTask(taskId: Int) {
        autoStageGuardDeadlines.remove(taskId)
        synchronized(pendingAutoStageLock) {
            if (pendingAutoStageTaskId == taskId) {
                pendingAutoStageFuture?.cancel(false)
                pendingAutoStageFuture = null
                pendingAutoStageTaskId = -1
            }
        }
    }

    private fun handleAutoStageOnLeave(leftTaskId: Int, leftPkg: String, enteredPkg: String) {
        val cfg = cachedConfig
        val nowUptime = SystemClock.uptimeMillis()
        val cooldownUntil = returnedTaskCooldowns[leftTaskId] ?: 0L
        val shouldSchedule = AutoStageLeavePolicy.shouldSchedule(
            autoStageEnabled = cfg.resolveConfigForPackage(leftPkg).autoStageOnLeave,
            inWhitelist = leftPkg in cfg.whitelistPackages,
            leftTaskId = leftTaskId,
            leftPkg = leftPkg,
            enteredPkg = enteredPkg,
            selfPkg = BuildConfig.APPLICATION_ID,
            nowUptimeMs = nowUptime,
            returnedCooldownUntilMs = cooldownUntil
        )
        if (!shouldSchedule) return

        val scheduledAtUptime = nowUptime
        synchronized(pendingAutoStageLock) {
            pendingAutoStageFuture?.cancel(false)
            pendingAutoStageTaskId = leftTaskId
            pendingAutoStageFuture = stateExecutor.schedule(
                { evaluateAndRunAutoStage(leftTaskId, leftPkg, scheduledAtUptime) },
                AutoStageLeavePolicy.INITIAL_SETTLE_DELAY_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun evaluateAndRunAutoStage(leftTaskId: Int, leftPkg: String, scheduledAtUptime: Long) {
        synchronized(pendingAutoStageLock) {
            if (pendingAutoStageTaskId != leftTaskId) return
        }
        val cfg = cachedConfig
        val nowUptime = SystemClock.uptimeMillis()
        val elapsedMs = nowUptime - scheduledAtUptime
        val snapshot = queryLeaveTaskSnapshot(leftTaskId)
        val transitionActive = isShellTransitionActive()
        val readiness = AutoStageLeavePolicy.evaluateReadiness(
            autoStageEnabled = cfg.resolveConfigForPackage(leftPkg).autoStageOnLeave,
            inWhitelist = leftPkg in cfg.whitelistPackages,
            snapshot = snapshot,
            transitionActive = transitionActive,
            elapsedMs = elapsedMs,
            nowUptimeMs = nowUptime,
            returnedCooldownUntilMs = returnedTaskCooldowns[leftTaskId] ?: 0L
        )
        when (readiness) {
            AutoStageReadiness.WAIT_TRANSITION -> {
                synchronized(pendingAutoStageLock) {
                    if (pendingAutoStageTaskId == leftTaskId) {
                        pendingAutoStageFuture = stateExecutor.schedule(
                            { evaluateAndRunAutoStage(leftTaskId, leftPkg, scheduledAtUptime) },
                            AutoStageLeavePolicy.POLL_INTERVAL_MS,
                            TimeUnit.MILLISECONDS
                        )
                    }
                }
            }
            AutoStageReadiness.ABORT -> {
                synchronized(pendingAutoStageLock) {
                    if (pendingAutoStageTaskId == leftTaskId) {
                        pendingAutoStageFuture = null
                        pendingAutoStageTaskId = -1
                    }
                }
                if (elapsedMs >= AutoStageLeavePolicy.MAX_WAIT_MS) {
                    log(
                        Log.INFO,
                        StageConstants.HOOK_TAG,
                        "[AutoStage] Aborted staging #$leftTaskId ($leftPkg) after ${elapsedMs}ms (visible=${snapshot.visibleOnDisplay0}, transition=$transitionActive, activityState=${snapshot.topActivityState})"
                    )
                }
            }
            AutoStageReadiness.STAGE_NOW -> {
                synchronized(pendingAutoStageLock) {
                    if (pendingAutoStageTaskId != leftTaskId) return
                    pendingAutoStageFuture = null
                    pendingAutoStageTaskId = -1
                }
                log(
                    Log.INFO,
                    StageConstants.HOOK_TAG,
                    "[AutoStage] Staging settled task #$leftTaskId ($leftPkg) after ${elapsedMs}ms (activityState=${snapshot.topActivityState})"
                )
                cancelPendingReap(leftTaskId)
                autoStageGuardDeadlines[leftTaskId] = SystemClock.uptimeMillis() + 4000L
                daemonIpcExecutor.execute {
                    try {
                        sendDaemonSocketCommand("STAGE_TASK $leftTaskId bg", timeoutMs = 2500)
                    } finally {
                        autoStageGuardDeadlines.remove(leftTaskId)
                    }
                    stateExecutor.execute {
                        syncPhantomDisplays()
                        refreshTaskStateSnapshot()
                        publishCurrentBeacon("auto_staged")
                    }
                }
            }
        }
    }

    private fun queryLeaveTaskSnapshot(taskId: Int): LeaveTaskSnapshot {
        return try {
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
                ?: return LeaveTaskSnapshot(false, false, false, false)
            val all = atm.javaClass.getMethod("getAllRootTaskInfos").invoke(atm) as? List<*>
                ?: return LeaveTaskSnapshot(false, false, false, false)
            var topD0TaskId = -1
            var existsOnD0 = false
            var visibleOnD0 = false
            var isRunning = false
            for (obj in all) {
                if (obj == null) continue
                val cls = obj.javaClass
                val tId = cls.getField("taskId").getInt(obj)
                val dId = cls.getField("displayId").getInt(obj)
                val visible = cls.getField("visible").getBoolean(obj)
                val running = runCatching { cls.getField("isRunning").getBoolean(obj) }.getOrDefault(true)
                if (dId == 0 && visible && topD0TaskId < 0) {
                    topD0TaskId = tId
                }
                if (tId == taskId && dId == 0) {
                    existsOnD0 = true
                    visibleOnD0 = visible
                    isRunning = running
                }
            }
            val activityState = if (existsOnD0) queryTopActivityState(taskId) else LeaveActivityState.UNKNOWN
            LeaveTaskSnapshot(
                existsOnDisplay0 = existsOnD0,
                isTopOnDisplay0 = existsOnD0 && topD0TaskId == taskId,
                visibleOnDisplay0 = visibleOnD0,
                isRunning = isRunning,
                topActivityState = activityState
            )
        } catch (_: Throwable) {
            LeaveTaskSnapshot(false, false, false, false)
        }
    }

    private fun queryTopActivityState(taskId: Int): LeaveActivityState {
        if (transitionControllerResolved.compareAndSet(false, true)) {
            resolveTransitionController()
        }
        val rwc = rootWindowContainerObj ?: return LeaveActivityState.UNKNOWN
        val anyTaskMethod = rwcAnyTaskForIdMethod ?: return LeaveActivityState.UNKNOWN
        val block = {
            runCatching {
                val task = anyTaskMethod.invoke(rwc, taskId) ?: return@runCatching LeaveActivityState.UNKNOWN
                val topMethod = taskTopRunningActivityMethod
                    ?: (findNoArgMethodDeep(task.javaClass, "topRunningActivityLocked")
                        ?: findNoArgMethodDeep(task.javaClass, "getTopNonFinishingActivity"))
                        ?.also { taskTopRunningActivityMethod = it }
                    ?: return@runCatching LeaveActivityState.UNKNOWN
                val ar = topMethod.invoke(task) ?: return@runCatching LeaveActivityState.FINISHING_OR_DESTROYED
                val stateMethod = arGetStateMethod
                    ?: findNoArgMethodDeep(ar.javaClass, "getState")?.also { arGetStateMethod = it }
                val stateName = stateMethod?.invoke(ar)?.toString()
                val inStopping = (taskSupervisorStoppingField?.get(taskSupervisorObj) as? Collection<*>)
                    ?.contains(ar) == true
                AutoStageLeavePolicy.classifyActivityState(stateName, inStopping)
            }.getOrDefault(LeaveActivityState.UNKNOWN)
        }
        return wmGlobalLockObj?.let { synchronized(it) { block() } } ?: block()
    }

    private fun isShellTransitionActive(): Boolean {
        if (transitionControllerResolved.compareAndSet(false, true)) {
            resolveTransitionController()
        }
        val tc = transitionControllerObj ?: return false
        val block = {
            try {
                val inTrans = tcInTransitionMethod?.invoke(tc) as? Boolean
                if (inTrans != null) {
                    inTrans
                } else {
                    val collecting = (tcIsCollectingMethod?.invoke(tc) as? Boolean) == true
                    val playing = (tcIsPlayingMethod?.invoke(tc) as? Boolean) == true
                    collecting || playing
                }
            } catch (_: Throwable) {
                false
            }
        }
        return wmGlobalLockObj?.let { synchronized(it) { block() } } ?: block()
    }

    private fun resolveTransitionController() {
        runCatching {
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) ?: return
            wmGlobalLockObj = findFieldDeep(atm.javaClass, "mGlobalLock")?.get(atm)
            val rwc = findFieldDeep(atm.javaClass, "mRootWindowContainer")?.get(atm)
            rootWindowContainerObj = rwc
            if (rwc != null) {
                rwcAnyTaskForIdMethod = findMethodDeep(rwc.javaClass, "anyTaskForId", Int::class.javaPrimitiveType!!)
            }
            val sup = findFieldDeep(atm.javaClass, "mTaskSupervisor")?.get(atm)
            taskSupervisorObj = sup
            if (sup != null) {
                taskSupervisorStoppingField = findFieldDeep(sup.javaClass, "mStoppingActivities")
            }

            var tc: Any? = findNoArgMethodDeep(atm.javaClass, "getTransitionController")?.let { m ->
                runCatching { m.invoke(atm) }.getOrNull()
            }
            if (tc == null) {
                val woc = findFieldDeep(atm.javaClass, "mWindowOrganizerController")?.get(atm)
                if (woc != null) {
                    tc = findFieldDeep(woc.javaClass, "mTransitionController")?.get(woc)
                }
            }
            if (tc == null && rwc != null) {
                tc = findFieldDeep(rwc.javaClass, "mTransitionController")?.get(rwc)
            }
            if (tc != null) {
                transitionControllerObj = tc
                tcInTransitionMethod = findNoArgMethodDeep(tc.javaClass, "inTransition")
                tcIsCollectingMethod = findNoArgMethodDeep(tc.javaClass, "isCollecting")
                tcIsPlayingMethod = findNoArgMethodDeep(tc.javaClass, "isPlaying")
                log(
                    Log.INFO,
                    StageConstants.HOOK_TAG,
                    "[AutoStage] TransitionController resolved (inTransition=${tcInTransitionMethod != null}, collecting=${tcIsCollectingMethod != null}, playing=${tcIsPlayingMethod != null}, activityGate=${rwcAnyTaskForIdMethod != null})"
                )
            }
        }
    }

    private fun findNoArgMethodDeep(start: Class<*>, name: String): Method? {
        var c: Class<*>? = start
        while (c != null) {
            val m = runCatching { c.getDeclaredMethod(name).apply { isAccessible = true } }.getOrNull()
            if (m != null) return m
            c = c.superclass
        }
        return null
    }

    private fun findMethodDeep(start: Class<*>, name: String, vararg params: Class<*>): Method? {
        var c: Class<*>? = start
        while (c != null) {
            val m = runCatching { c.getDeclaredMethod(name, *params).apply { isAccessible = true } }.getOrNull()
            if (m != null) return m
            c = c.superclass
        }
        return null
    }

    private fun findFieldDeep(start: Class<*>, name: String): Field? {
        var c: Class<*>? = start
        while (c != null) {
            val f = runCatching { c.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            if (f != null) return f
            c = c.superclass
        }
        return null
    }

    private fun sendDaemonSocketCommand(cmd: String, timeoutMs: Int = 1500) {
        val tryLoopbackFirst = preferDaemonLoopback
        if (tryLoopbackFirst) {
            if (sendDaemonLoopbackCommand(cmd, timeoutMs) || sendDaemonLocalSocketCommand(cmd, timeoutMs)) {
                return
            }
        } else {
            if (sendDaemonLocalSocketCommand(cmd, timeoutMs)) return
            if (sendDaemonLoopbackCommand(cmd, timeoutMs)) {
                preferDaemonLoopback = true
                if (!loggedLoopbackFallback) {
                    loggedLoopbackFallback = true
                    log(Log.INFO, StageConstants.HOOK_TAG, "Daemon LocalSocket unavailable; using authenticated loopback")
                }
                return
            }
        }
    }

    private fun sendDaemonLocalSocketCommand(cmd: String, timeoutMs: Int): Boolean {
        return try {
            LocalSocket().use { sock ->
                sock.connect(LocalSocketAddress(StageConstants.DAEMON_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                sock.soTimeout = timeoutMs
                val writer = BufferedWriter(OutputStreamWriter(sock.outputStream, StandardCharsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(sock.inputStream, StandardCharsets.UTF_8))
                writer.write(cmd)
                writer.newLine()
                writer.flush()
                reader.readLine()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun sendDaemonLoopbackCommand(cmd: String, timeoutMs: Int): Boolean {
        val ep = DaemonLoopbackAuth.readEndpointFile(File(StageConstants.DAEMON_SYS_ENDPOINT_PATH))
            ?: return false
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(StageConstants.DAEMON_LOOPBACK_HOST, ep.port), timeoutMs)
                sock.tcpNoDelay = true
                sock.soTimeout = timeoutMs
                val out = sock.getOutputStream()
                out.write(DaemonLoopbackAuth.formatAuthLine(ep.token).toByteArray(StandardCharsets.UTF_8))
                out.flush()
                val ack = DaemonLoopbackAuth.readAsciiLine(sock.getInputStream(), 64)
                if (ack != StageConstants.DAEMON_AUTH_OK) return false
                val writer = BufferedWriter(OutputStreamWriter(out, StandardCharsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                writer.write(cmd)
                writer.newLine()
                writer.flush()
                reader.readLine()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun prepareSystemEndpointFile() {
        runCatching {
            val file = File(StageConstants.DAEMON_SYS_ENDPOINT_PATH)
            if (!file.exists()) {
                file.parentFile?.mkdirs()
                file.createNewFile()
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
            }
        }
    }

    private fun startWatchdog() {
        Thread {
            try {
                Thread.sleep(10_000L)
                awaitBootCompleted()
                recoverStaleMutedAppsOnBoot()
                prepareSystemEndpointFile()
                registerCommandReceiver()
                registerDisplayListener()
                registerTaskListener()
                refreshRuntimeState()
                publishCurrentBeacon("ready")
                wakeDaemonOnBoot()
            } catch (t: Throwable) {
                log(Log.WARN, StageConstants.HOOK_TAG, "Watchdog error: ${t.message}")
            }
        }.apply {
            isDaemon = true
            name = "VirtualStage-SysWatchdog"
            start()
        }
    }

    private fun registerDisplayListener() {
        if (!displayListenerRegistered.compareAndSet(false, true)) return
        val ctx = SystemServerEnv.systemContext() ?: run {
            displayListenerRegistered.set(false)
            return
        }
        val dm = ctx.getSystemService(DisplayManager::class.java) ?: run {
            displayListenerRegistered.set(false)
            return
        }
        syncPhantomDisplays()
        dm.registerDisplayListener(object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                updatePhantomDisplayEntry(dm, displayId)
                if (phantomDisplayToGroup.containsKey(displayId)) {
                    refreshScheduler.request("display_added")
                }
            }

            override fun onDisplayRemoved(displayId: Int) {
                if (phantomDisplayToGroup.remove(displayId) != null) {
                    refreshScheduler.request("display_removed")
                }
            }

            override fun onDisplayChanged(displayId: Int) {
                updatePhantomDisplayEntry(dm, displayId)
            }
        }, Handler(Looper.getMainLooper()))
    }

    private fun syncPhantomDisplays() {
        val dm = SystemServerEnv.systemContext()?.getSystemService(DisplayManager::class.java) ?: return
        runCatching {
            val current = dm.displays
            val aliveIds = HashSet<Int>(current.size)
            for (d in current) {
                if (d.displayId > 0 && d.name?.startsWith("VirtualStage-") == true) {
                    aliveIds.add(d.displayId)
                    phantomDisplayToGroup[d.displayId] = readDisplayGroupId(d)
                }
            }
            phantomDisplayToGroup.keys.retainAll(aliveIds)
        }
    }

    private fun updatePhantomDisplayEntry(dm: DisplayManager, displayId: Int) {
        if (displayId <= 0) return
        runCatching {
            val d = dm.getDisplay(displayId)
            if (d != null && d.name?.startsWith("VirtualStage-") == true) {
                phantomDisplayToGroup[displayId] = readDisplayGroupId(d)
            } else {
                phantomDisplayToGroup.remove(displayId)
            }
        }
    }

    private fun readDisplayGroupId(display: android.view.Display): Int {
        return try {
            val diClass = Class.forName("android.view.DisplayInfo")
            val info = diClass.getConstructor().newInstance()
            display.javaClass.getMethod("getDisplayInfo", diClass).invoke(display, info)
            diClass.getField("displayGroupId").getInt(info)
        } catch (_: Throwable) {
            0
        }
    }

    private fun awaitBootCompleted() {
        val sp = Class.forName("android.os.SystemProperties")
        val get = sp.getMethod("get", String::class.java, String::class.java)
        val deadline = System.currentTimeMillis() + 180_000L
        while (System.currentTimeMillis() < deadline) {
            val done = get.invoke(null, "sys.boot_completed", "0") as? String
            if (done == "1") return
            Thread.sleep(2000L)
        }
    }

    private fun registerCommandReceiver() {
        if (!receiverRegistered.compareAndSet(false, true)) return
        val ctx = SystemServerEnv.systemContext() ?: run {
            receiverRegistered.set(false)
            return
        }
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val senderUid = runCatching {
                        if (Build.VERSION.SDK_INT >= 34) {
                            (BroadcastReceiver::class.java.getMethod("getSentFromUid").invoke(this) as? Number)?.toInt()
                        } else {
                            val m = BroadcastReceiver::class.java.getDeclaredMethod("getSendingUid")
                            m.isAccessible = true
                            (m.invoke(this) as? Number)?.toInt()
                        }
                    }.getOrNull()
                        ?: runCatching {
                            val m = BroadcastReceiver::class.java.getDeclaredMethod("getSendingUid")
                            m.isAccessible = true
                            (m.invoke(this) as? Number)?.toInt()
                        }.getOrNull()
                    val appUid = context?.packageManager?.let { pm ->
                        runCatching { pm.getPackageUid(BuildConfig.APPLICATION_ID, 0) }.getOrNull()
                    }
                    if (senderUid != 0 && senderUid != Process.myUid() && senderUid != appUid) {
                        log(Log.WARN, StageConstants.HOOK_TAG, "Ignored unauthorized broadcast from uid=$senderUid")
                        return
                    }

                    refreshRuntimeState(forceWhitelistRefresh = intent?.action == StageConstants.ACTION_CONFIG_UPDATED)
                    val ctrl = blackoutController ?: return
                    val reason = intent?.getStringExtra(StageConstants.EXTRA_REASON) ?: "broadcast"
                    when (intent?.action) {
                        StageConstants.ACTION_BLACKOUT_ON ->
                            ctrl.setBlackout(true, cachedConfig.blackoutTimeoutMinutes, reason)
                        StageConstants.ACTION_BLACKOUT_OFF ->
                            ctrl.setBlackout(false, cachedConfig.blackoutTimeoutMinutes, reason)
                        StageConstants.ACTION_BLACKOUT_TOGGLE ->
                            ctrl.toggleBlackout(cachedConfig.blackoutTimeoutMinutes, reason)
                        StageConstants.ACTION_CONFIG_UPDATED,
                        StageConstants.ACTION_PING_SYSTEM ->
                            publishCurrentBeacon(reason)
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(StageConstants.ACTION_BLACKOUT_ON)
                addAction(StageConstants.ACTION_BLACKOUT_OFF)
                addAction(StageConstants.ACTION_BLACKOUT_TOGGLE)
                addAction(StageConstants.ACTION_CONFIG_UPDATED)
                addAction(StageConstants.ACTION_PING_SYSTEM)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, filter)
            }
            log(Log.INFO, StageConstants.HOOK_TAG, "Registered system_server command receiver")
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            log(Log.WARN, StageConstants.HOOK_TAG, "Failed to register command receiver: ${t.message}")
        }
    }

    private val stateExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "VirtualStage-StateWorker").apply { isDaemon = true }
    }
    private val daemonIpcExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VirtualStage-DaemonIpc").apply { isDaemon = true }
    }
    private val refreshScheduler = CoalescingRefreshScheduler(
        minIntervalMs = 200L,
        scheduleDelayed = { delayMs, runnable ->
            stateExecutor.schedule(runnable, delayMs, TimeUnit.MILLISECONDS)
        },
        onRefresh = { reason ->
            refreshRuntimeState()
            publishCurrentBeacon(reason)
        }
    )

    private fun registerTaskListener() {
        if (!taskListenerRegistered.compareAndSet(false, true)) return
        val cl = sysClassLoader ?: return
        try {
            val tcClass = Class.forName("com.android.server.wm.TaskChangeNotificationController", false, cl)
            var hooked = 0
            tcClass.declaredMethods.firstOrNull {
                it.name == "notifyTaskStackChanged" && it.parameterTypes.isEmpty()
            }?.let { method ->
                method.isAccessible = true
                deoptimize(method)
                hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                    val res = chain.proceed()
                    refreshScheduler.request("task_changed")
                    res
                }
                hooked++
            }
            tcClass.declaredMethods.firstOrNull {
                it.name == "notifyTaskDisplayChanged" && it.parameterTypes.size == 2
            }?.let { method ->
                method.isAccessible = true
                deoptimize(method)
                hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                    val res = chain.proceed()
                    refreshScheduler.request("task_display_changed")
                    res
                }
                hooked++
            }
            if (hooked > 0) {
                log(Log.INFO, StageConstants.HOOK_TAG, "Hooked TaskChangeNotificationController ($hooked methods)")
            } else {
                taskListenerRegistered.set(false)
            }
        } catch (t: Throwable) {
            taskListenerRegistered.set(false)
            log(Log.WARN, StageConstants.HOOK_TAG, "TaskChangeNotificationController hook skipped: ${t.message}")
        }
    }

    @SuppressLint("WrongConstant")
    private fun wakeDaemonOnBoot() {
        val ctx = SystemServerEnv.systemContext() ?: return
        runCatching {
            val intent = Intent(StageConstants.ACTION_PING_SYSTEM).apply {
                setClassName(BuildConfig.APPLICATION_ID, "com.virtualstage.receiver.BootCompletedReceiver")
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or 0x01000000)
            }
            if (Build.VERSION.SDK_INT >= 34) {
                val opts = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                ctx.sendBroadcast(intent, null, opts)
            } else {
                ctx.sendBroadcast(intent)
            }
            log(Log.INFO, StageConstants.HOOK_TAG, "Sent boot wakeup broadcast to BootCompletedReceiver")
        }
    }

    private fun recoverStaleMutedAppsOnBoot() {
        runCatching {
            val raw = SystemServerEnv.readMutedAppsRaw(null)
            val stale = MutedAppEntry.fromJsonArrayString(raw)
            if (stale.isEmpty()) return
            val ctx = SystemServerEnv.systemContext() ?: return
            val appOps = ctx.getSystemService(AppOpsManager::class.java) ?: return
            val setMode = AppOpsManager::class.java.getMethod(
                "setMode",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                Int::class.javaPrimitiveType
            )
            var restored = 0
            for (entry in stale) {
                runCatching {
                    setMode.invoke(appOps, 28 /* OP_PLAY_AUDIO */, entry.uid, entry.packageName, entry.prevMode)
                    restored++
                }
            }
            SystemServerEnv.writeMutedAppsRaw(null, "")
            log(Log.INFO, StageConstants.HOOK_TAG, "[AudioFocus] Boot recovered $restored stale muted app(s)")
        }
    }

    private fun publishCurrentBeacon(stage: String) {
        SystemServerEnv.publishBeacon(
            ctx = null,
            stage = stage,
            powerKeyHooked = powerKeyHooked,
            goToSleepHooked = goToSleepHooked,
            freezerHooked = freezerHooked,
            displayControlReady = blackoutController?.isDisplayControlReady == true,
            audioFocusHooked = audioFocusHooked,
            oemHooksCount = oemHooksCount,
            lockScreenHooksCount = lockScreenHooksCount,
            blackoutActive = blackoutController?.isBlackoutActive() == true,
            topDisplay0Package = topDisplay0Package,
            stagedCount = stagedCount
        )
    }
}
