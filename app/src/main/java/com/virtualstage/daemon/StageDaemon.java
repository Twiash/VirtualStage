package com.virtualstage.daemon;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.system.Os;
import android.util.Log;
import com.virtualstage.model.DaemonLoopbackAuth;
import com.virtualstage.model.LoopbackEndpoint;
import com.virtualstage.model.StageConfig;
import com.virtualstage.model.StageConstants;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Root app_process daemon orchestrating VirtualDisplayPool, task staging
 * (moveRootTaskToDisplay), PARTIAL_WAKE_LOCK, binary preview streaming,
 * and battery/slot watchdogs.
 */
@SuppressLint("PrivateApi")
public final class StageDaemon {
    private static final String TAG = StageConstants.DAEMON_TAG;
    private static final String APP_PACKAGE = com.virtualstage.BuildConfig.APPLICATION_ID;
    private static final String DAEMON_APK_PATH = resolveApkPath();
    private static final int FLAG_RECEIVER_INCLUDE_BACKGROUND = 0x01000000;
    private static final int MAX_CLIENT_THREADS = 16;

    private final Context systemContext;
    private final boolean shizukuMode;
    private final PowerManager powerManager;
    private final Object atm;
    private final Method moveRootTaskMethod;
    private final Method moveRootTaskToBottomMethod;
    private final Method getTasksOnDisplayMethod;
    private final Method startActivityFromRecentsMethod;

    private final AtomicBoolean running = new AtomicBoolean(true);
    private final VirtualDisplayPool displayPool;
    private final FrameCaptureService captureService;
    private final H264PreviewService h264Service;
    private final InputInjectionService inputService;
    private final DaemonSettingsBridge settingsBridge;
    private final StagedAudioMuteManager muteManager;
    private final StageResourceMonitor resourceMonitor;
    private final VirtualAdbServer virtualAdbServer;
    private final StageSafetyPolicy safetyPolicy = new StageSafetyPolicy();
    private final Map<String, Integer> uidCache = new HashMap<>();
    private final VirtualDisplayPool.TaskQuery taskQuery = this::queryTasksOnDisplay;

    private volatile LocalServerSocket serverSocket;
    private volatile ServerSocket tcpServerSocket;
    private volatile String loopbackToken;
    private volatile int loopbackPort = -1;
    private PowerManager.WakeLock wakeLock;
    private int cachedAppUid = -1;
    private int lastNotifiedStagedCount = 0;
    private String lastNotifiedStagedSig = "";
    private long lastNotifiedStagedAtMs = 0L;

    private static String resolveApkPath() {
        String cp = System.getenv("CLASSPATH");
        return cp != null ? cp.trim() : "";
    }

    StageDaemon(Context ctx, boolean shizukuMode) throws Exception {
        this.systemContext = ctx;
        this.shizukuMode = shizukuMode;
        DisplayManager displayManager = ctx.getSystemService(DisplayManager.class);
        this.powerManager = ctx.getSystemService(PowerManager.class);

        Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
        this.atm = atmClass.getMethod("getService").invoke(null);
        this.moveRootTaskMethod = atm.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class);
        Method moveToBottomMethod = null;
        try {
            moveToBottomMethod = atm.getClass().getMethod("moveRootTaskToDisplayToBottom", int.class, int.class);
        } catch (Throwable ignored) {
        }
        this.moveRootTaskToBottomMethod = moveToBottomMethod;
        this.getTasksOnDisplayMethod = atm.getClass().getMethod("getAllRootTaskInfosOnDisplay", int.class);
        Method recentsMethod = null;
        try {
            recentsMethod = atm.getClass().getMethod("startActivityFromRecents", int.class, Bundle.class);
        } catch (Throwable t) {
            Log.w(TAG, "startActivityFromRecents unavailable: " + t.getMessage());
        }
        this.startActivityFromRecentsMethod = recentsMethod;

        String suffix = shizukuMode ? "_shizuku" : "";
        this.displayPool = new VirtualDisplayPool(displayManager, powerManager);
        this.captureService = new FrameCaptureService(displayPool, running);
        this.h264Service = new H264PreviewService(displayPool, running);
        this.inputService = new InputInjectionService(displayPool, running);
        this.settingsBridge = new DaemonSettingsBridge(
                ctx,
                new File("/data/local/tmp/virtualstage_config" + suffix + ".json"),
                shizukuMode
        );
        this.muteManager = new StagedAudioMuteManager(
                ctx,
                settingsBridge,
                () -> sendSystemBroadcast(StageConstants.ACTION_CONFIG_UPDATED, "mute_changed"),
                "/data/local/tmp/virtualstage_muted" + suffix + ".json"
        );
        this.resourceMonitor = new StageResourceMonitor("/data/local/tmp/virtualstage_sessions" + suffix + ".json");
        this.virtualAdbServer = new VirtualAdbServer(createBridgeBackend(), displayPool::unpinAllBridgeSlots);
        this.muteManager.recoverStaleMutes(Collections.emptySet());
        refreshAppUid();
        this.virtualAdbServer.reconfigure(readConfig());
    }

    private VirtualAdbCommandRouter.BridgeBackend createBridgeBackend() {
        return new VirtualAdbCommandRouter.BridgeBackend() {
            @Override
            public int ensureBridgeDisplay() {
                StageConfig cfg = readConfig();
                int pref = virtualAdbServer.getBoundDisplayId();
                int id = displayPool.ensureBridgeVirtualDisplay(
                        cfg.getAdbBridgeWidth(),
                        cfg.getAdbBridgeHeight(),
                        cfg.getAdbBridgeDpi(),
                        pref,
                        taskQuery
                );
                if (id > 0) {
                    virtualAdbServer.setBoundDisplayId(id);
                }
                return id;
            }

            @Override
            public VirtualDisplayPool.DisplayGeometry getBridgeGeometry(int displayId) {
                VirtualDisplayPool.StageSlot slot = displayPool.findSlotByDisplayId(displayId);
                if (slot != null) {
                    return displayPool.queryDisplayGeometry(slot);
                }
                StageConfig cfg = readConfig();
                return new VirtualDisplayPool.DisplayGeometry(cfg.getAdbBridgeWidth(), cfg.getAdbBridgeHeight(), 0);
            }

            @Override
            public int getBridgeDpi(int displayId) {
                VirtualDisplayPool.StageSlot slot = displayPool.findSlotByDisplayId(displayId);
                return slot != null ? slot.dpi : readConfig().getAdbBridgeDpi();
            }

            @Override
            public int getProcessPid() {
                return Process.myPid();
            }

            @Override
            public FrameCaptureService.RawFrame captureRgba(int displayId) {
                VirtualDisplayPool.StageSlot slot = displayPool.findSlotByDisplayId(displayId);
                return slot != null ? captureService.captureSlotRgba(slot) : null;
            }

            @Override
            public byte[] capturePng(int displayId) {
                VirtualDisplayPool.StageSlot slot = displayPool.findSlotByDisplayId(displayId);
                return slot != null ? captureService.captureSlotPng(slot) : null;
            }

            @Override
            public byte[] captureJpeg(int displayId, int quality) {
                VirtualDisplayPool.StageSlot slot = displayPool.findSlotByDisplayId(displayId);
                return slot != null ? captureService.captureSlotJpegBytes(slot, 0, quality) : null;
            }

            @Override
            public boolean injectTap(int displayId, float x, float y) {
                return inputService.injectTap(displayId, x, y);
            }

            @Override
            public boolean injectSwipe(int displayId, float x1, float y1, float x2, float y2, long durationMs) {
                return inputService.injectSwipe(displayId, x1, y1, x2, y2, durationMs);
            }

            @Override
            public boolean injectKey(int displayId, int keyCode) {
                return inputService.injectKey(displayId, keyCode);
            }

            @Override
            public boolean injectKeyAction(int displayId, int keyCode, boolean down) {
                return inputService.injectKeyAction(displayId, keyCode, down);
            }

            @Override
            public boolean injectTouchAction(int displayId, PointerTracker tracker, char action, int pointerId, float x, float y) {
                return inputService.injectTouchAction(displayId, tracker, action, pointerId, x, y);
            }

            @Override
            public void cancelTouchTracker(int displayId, PointerTracker tracker) {
                inputService.cancelTouchTracker(displayId, tracker);
            }

            @Override
            public String launchOnBridgeDisplay(int displayId, List<String> amStartArgs) {
                String targetPkg = extractPackageFromAmStartArgs(amStartArgs);
                if (targetPkg != null && !targetPkg.isEmpty()) {
                    try {
                        for (TaskSummary t : queryTasksOnDisplay(0)) {
                            if (targetPkg.equals(t.packageName)) {
                                moveRootTaskMethod.invoke(atm, t.taskId, displayId);
                                Log.i(TAG, "Bridge migrated existing task #" + t.taskId + " (" + targetPkg + ") -> D#" + displayId);
                                break;
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Bridge pre-migrate check failed for " + targetPkg + ": " + t.getMessage());
                    }
                }
                List<String> cmd = new ArrayList<>();
                cmd.add("am");
                cmd.add("start");
                cmd.add("--display");
                cmd.add(String.valueOf(displayId));
                for (String a : amStartArgs) {
                    if (a != null && !a.isEmpty()) cmd.add(a);
                }
                String out = runSafeProcess(cmd);
                reconcileResourceAndMuteState(readConfig(), readDeviceBatteryInfo(), false, null);
                syncWakeLock();
                return out;
            }

            @Override
            public boolean forceStopPackage(String pkg) {
                if (!VirtualAdbProtocolHelper.isValidPackageOrComponent(pkg)) return false;
                try {
                    Object am = systemContext.getSystemService(Context.ACTIVITY_SERVICE);
                    Method m = am.getClass().getMethod("forceStopPackage", String.class);
                    m.invoke(am, pkg);
                    return true;
                } catch (Throwable ignored) {
                    List<String> cmd = Arrays.asList("am", "force-stop", pkg);
                    runSafeProcess(cmd);
                    return true;
                }
            }

            @Override
            public TaskSummary getTopTaskOnDisplay(int displayId) {
                try {
                    List<TaskSummary> tasks = queryTasksOnDisplay(displayId);
                    return tasks.isEmpty() ? null : tasks.get(0);
                } catch (Throwable ignored) {
                    return null;
                }
            }

            @Override
            public String listPackages(String filter) {
                StringBuilder sb = new StringBuilder();
                try {
                    List<ApplicationInfo> apps = systemContext.getPackageManager().getInstalledApplications(0);
                    for (ApplicationInfo ai : apps) {
                        if (ai.packageName == null) continue;
                        if (filter != null && !filter.isEmpty() && !ai.packageName.contains(filter)) continue;
                        sb.append("package:").append(ai.packageName).append('\n');
                    }
                } catch (Throwable ignored) {
                }
                return sb.toString();
            }

            @Override
            public String getPackagePath(String pkg) {
                try {
                    ApplicationInfo ai = systemContext.getPackageManager().getApplicationInfo(pkg, 0);
                    return ai != null && ai.sourceDir != null ? "package:" + ai.sourceDir + "\n" : "";
                } catch (Throwable ignored) {
                    return "";
                }
            }

            @Override
            public String getSafeProp(String key) {
                if (key == null) return "";
                switch (key) {
                    case "ro.build.version.sdk":
                        return String.valueOf(android.os.Build.VERSION.SDK_INT);
                    case "ro.build.version.release":
                        return android.os.Build.VERSION.RELEASE != null ? android.os.Build.VERSION.RELEASE : "";
                    case "ro.product.cpu.abi":
                        return android.os.Build.SUPPORTED_ABIS.length > 0 ? android.os.Build.SUPPORTED_ABIS[0] : "arm64-v8a";
                    case "ro.product.cpu.abilist":
                        return String.join(",", android.os.Build.SUPPORTED_ABIS);
                    case "ro.product.model":
                        return android.os.Build.MODEL != null ? android.os.Build.MODEL : "VirtualStage";
                    case "ro.product.device":
                        return android.os.Build.DEVICE != null ? android.os.Build.DEVICE : "virtualstage";
                    default:
                        return "";
                }
            }
        };
    }

    private static String extractPackageFromAmStartArgs(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if ("-n".equals(a) && i + 1 < args.size()) {
                String comp = args.get(i + 1);
                int slash = comp.indexOf('/');
                return slash > 0 ? comp.substring(0, slash) : comp;
            }
            if ("-p".equals(a) && i + 1 < args.size()) {
                return args.get(i + 1);
            }
        }
        return null;
    }

    private static String runSafeProcess(List<String> cmd) {
        try {
            java.lang.Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            proc.waitFor(5, TimeUnit.SECONDS);
            return sb.toString();
        } catch (Throwable t) {
            return "Error: " + t.getMessage() + "\n";
        }
    }

    public static void main(String[] args) throws Exception {
        if (args != null && args.length > 0 && !"--serve".equals(args[0])) {
            String cmd = "--cmd".equals(args[0]) && args.length > 1
                    ? String.join(" ", Arrays.copyOfRange(args, 1, args.length))
                    : String.join(" ", args);
            System.out.println(sendLocalCommand(cmd));
            return;
        }
        Looper.prepareMainLooper();
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object at = atClass.getMethod("systemMain").invoke(null);
        Context ctx = (Context) atClass.getMethod("getSystemContext").invoke(at);

        StageDaemon daemon = new StageDaemon(ctx, false);
        daemon.startWatchdog();
        daemon.serveLoop();
    }

    private void refreshAppUid() {
        try {
            cachedAppUid = systemContext.getPackageManager().getPackageUid(APP_PACKAGE, 0);
        } catch (PackageManager.NameNotFoundException ignored) {
            cachedAppUid = -1;
        } catch (Throwable t) {
            Log.w(TAG, "getPackageUid failed: " + t.getMessage());
        }
    }

    private boolean isAuthorizedUid(int uid) {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == 2000) return true;
        if (cachedAppUid < 0) refreshAppUid();
        return cachedAppUid > 0 && uid == cachedAppUid;
    }

    private static String sendLocalCommand(String cmd) {
        try (LocalSocket sock = new LocalSocket()) {
            sock.connect(new LocalSocketAddress(
                    StageConstants.DAEMON_SOCKET_NAME,
                    LocalSocketAddress.Namespace.ABSTRACT));
            sock.setSoTimeout(3000);
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            writer.write(cmd);
            writer.write('\n');
            writer.flush();
            String resp = reader.readLine();
            return resp != null ? resp : errorJson("empty response");
        } catch (Throwable t) {
            return errorJson("connect failed: " + t.getMessage());
        }
    }

    void startWatchdog() {
        Thread t = new Thread(() -> {
            while (running.get()) {
                try {
                    Thread.sleep(5000L);
                    if (!running.get()) break;
                    StageConfig cfg = readConfig();
                    StageResourceMonitor.DeviceBatteryInfo bat = readDeviceBatteryInfo();
                    int pct = bat.percent;
                    if (pct >= 0 && cfg.getMinBatteryPercent() > 0 && pct <= cfg.getMinBatteryPercent()) {
                        if (isBlackoutActiveFromBeacon()) {
                            Log.w(TAG, "Battery " + pct + "% <= min " + cfg.getMinBatteryPercent() + "%, forcing blackout off");
                            sendSystemBroadcast(StageConstants.ACTION_BLACKOUT_OFF, "low_battery");
                        }
                    }
                    displayPool.reapDeadSlots(taskQuery);
                    reconcileResourceAndMuteState(cfg, bat, false, null);
                    int stagedCount = countStagedTasks();
                    StageSafetyPolicy.TriggerResult safetyTrigger = safetyPolicy.evaluate(
                            cfg, bat.percent, bat.tempC, bat.charging, stagedCount
                    );
                    if (safetyTrigger != null) {
                        Log.w(TAG, "Safety guard triggered: " + safetyTrigger.reason
                                + " (value=" + safetyTrigger.displayValue
                                + ", staged=" + stagedCount + ")");
                        unstageAllTasks(safetyTrigger.reason);
                        displayPool.releaseAll();
                        releaseWakeLock();
                        sendSafetyAlertToApp(safetyTrigger.reason, safetyTrigger.displayValue, stagedCount);
                    }
                    syncWakeLock();
                    FgaBridgeHelper.refreshEndpointsIfEmpty(systemContext, shizukuMode, loopbackPort, loopbackToken, Process.myPid());
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable tr) {
                    Log.w(TAG, "Watchdog error: " + tr.getMessage());
                }
            }
        }, "VirtualStage-Watchdog");
        t.setDaemon(true);
        t.start();
    }

    private boolean isBlackoutActiveFromBeacon() {
        try {
            String raw = settingsBridge.readBeaconRaw();
            if (raw == null || raw.isEmpty()) return false;
            return new JSONObject(raw).optBoolean("blackoutActive", false);
        } catch (Throwable t) {
            return false;
        }
    }

    private StageConfig readConfig() {
        return settingsBridge.readConfig(false);
    }

    private int readBatteryPercent() {
        return readDeviceBatteryInfo().percent;
    }

    private StageResourceMonitor.DeviceBatteryInfo readDeviceBatteryInfo() {
        int pct = -1;
        float tempC = Float.NaN;
        int voltageMv = 0;
        int currentRaw = 0;
        boolean charging = false;
        try {
            Intent intent = systemContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent != null) {
                int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) pct = (level * 100) / scale;
                int tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                if (tempTenths != Integer.MIN_VALUE && tempTenths > -500 && tempTenths < 1500) {
                    tempC = tempTenths / 10f;
                }
                voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
                int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL
                        || plugged != 0;
            }
            BatteryManager bm = systemContext.getSystemService(BatteryManager.class);
            if (bm != null) {
                if (pct < 0) {
                    int cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                    if (cap >= 0 && cap <= 100) pct = cap;
                }
                currentRaw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            }
        } catch (Throwable ignored) {
        }
        if (pct < 0) {
            int cap = ProcStatsParser.parseSysfsInt(readSysfsText("/sys/class/power_supply/battery/capacity"), -1);
            if (cap >= 0 && cap <= 100) pct = cap;
        }
        if (!Float.isFinite(tempC)) {
            tempC = ProcStatsParser.parseSysfsTempC(readSysfsText("/sys/class/power_supply/battery/temp"));
        }
        if (voltageMv <= 0) {
            voltageMv = ProcStatsParser.parseSysfsVoltageMv(readSysfsText("/sys/class/power_supply/battery/voltage_now"));
        }
        if (currentRaw == 0 || currentRaw == Integer.MIN_VALUE) {
            currentRaw = ProcStatsParser.parseSysfsInt(readSysfsText("/sys/class/power_supply/battery/current_now"), 0);
        }
        if (!charging) {
            charging = ProcStatsParser.parseSysfsCharging(readSysfsText("/sys/class/power_supply/battery/status"));
        }
        float watts = ProcStatsParser.computePowerWatts(currentRaw, voltageMv);
        return new StageResourceMonitor.DeviceBatteryInfo(pct, tempC, watts, charging);
    }

    private static String readSysfsText(String path) {
        try {
            java.io.File file = new java.io.File(path);
            if (!file.isFile()) return null;
            return new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void serveLoop() throws Exception {
        ThreadPoolExecutor clientPool = new ThreadPoolExecutor(
                2,
                MAX_CLIENT_THREADS,
                30L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new ThreadFactory() {
                    private final AtomicInteger tid = new AtomicInteger(1);

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "VirtualStage-Client-" + tid.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                }
        );

        LocalServerSocket server = new LocalServerSocket(StageConstants.DAEMON_SOCKET_NAME);
        this.serverSocket = server;
        Log.i(TAG, "StageDaemon listening on @" + StageConstants.DAEMON_SOCKET_NAME + " pid=" + Process.myPid());
        startLoopbackListener(clientPool);
        try {
            while (running.get()) {
                final LocalSocket client;
                try {
                    client = server.accept();
                } catch (IOException e) {
                    if (!running.get()) break;
                    throw e;
                }
                try {
                    clientPool.execute(() -> handleClient(client));
                } catch (RejectedExecutionException full) {
                    Log.w(TAG, "Client pool saturated (max=" + MAX_CLIENT_THREADS + "), dropping connection");
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        } finally {
            closeServerQuietly(server);
            closeTcpServerQuietly(tcpServerSocket);
            clearLoopbackEndpoints();
            clientPool.shutdownNow();
            releaseWakeLock();
            displayPool.shutdown();
        }
    }

    void startLoopbackListenerForService(ExecutorService clientPool) {
        startLoopbackListener(clientPool);
    }

    private void startLoopbackListener(ExecutorService clientPool) {
        try {
            String token = DaemonLoopbackAuth.generateToken();
            ServerSocket tcp = new ServerSocket(0, 16, InetAddress.getByName(StageConstants.DAEMON_LOOPBACK_HOST));
            this.loopbackToken = token;
            this.loopbackPort = tcp.getLocalPort();
            this.tcpServerSocket = tcp;
            publishLoopbackEndpoints();
            Log.i(TAG, "StageDaemon loopback listening on " + StageConstants.DAEMON_LOOPBACK_HOST + ":" + loopbackPort);

            Thread acceptThread = new Thread(() -> {
                while (running.get()) {
                    final Socket tcpClient;
                    try {
                        tcpClient = tcp.accept();
                    } catch (IOException e) {
                        if (!running.get() || tcp.isClosed()) break;
                        Log.w(TAG, "Loopback accept failed: " + e.getMessage());
                        continue;
                    }
                    try {
                        clientPool.execute(() -> handleTcpClient(tcpClient));
                    } catch (RejectedExecutionException full) {
                        Log.w(TAG, "Client pool saturated (loopback), dropping connection");
                        try {
                            tcpClient.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
            }, "VirtualStage-TcpAccept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        } catch (Throwable t) {
            Log.w(TAG, "Loopback listener unavailable: " + t.getMessage());
        }
    }

    private void publishLoopbackEndpoints() {
        if (shizukuMode) return;
        int port = this.loopbackPort;
        String token = this.loopbackToken;
        if (port <= 0 || token == null) return;
        String json = new LoopbackEndpoint(port, token, Process.myPid()).toJson();

        if (cachedAppUid <= 0) refreshAppUid();
        File appEndpoint = resolveAppEndpointFile();
        if (appEndpoint != null) {
            writeEndpointSecurely(appEndpoint, json, cachedAppUid > 0 ? cachedAppUid : -1);
        }
        writeEndpointSecurely(new File(StageConstants.DAEMON_SYS_ENDPOINT_PATH), json, Process.SYSTEM_UID);
        FgaBridgeHelper.publishEndpoints(systemContext, shizukuMode, json);
    }

    private void clearLoopbackEndpoints() {
        if (shizukuMode) return;
        File appEndpoint = resolveAppEndpointFile();
        if (appEndpoint != null && appEndpoint.exists()) {
            DaemonLoopbackAuth.writeFileInPlace(appEndpoint, "");
        }
        File sysEndpoint = new File(StageConstants.DAEMON_SYS_ENDPOINT_PATH);
        if (sysEndpoint.exists()) {
            DaemonLoopbackAuth.writeFileInPlace(sysEndpoint, "");
        }
        FgaBridgeHelper.clearEndpoints(systemContext, shizukuMode);
    }

    private File resolveAppEndpointFile() {
        try {
            ApplicationInfo info = systemContext.getPackageManager().getApplicationInfo(APP_PACKAGE, 0);
            if (info != null && info.dataDir != null && !info.dataDir.isEmpty()) {
                return new File(new File(info.dataDir, "files"), StageConstants.DAEMON_APP_ENDPOINT_FILE);
            }
        } catch (Throwable ignored) {
        }
        return new File("/data/user/0/" + APP_PACKAGE + "/files/" + StageConstants.DAEMON_APP_ENDPOINT_FILE);
    }

    private void writeEndpointSecurely(File file, String json, int ownerUid) {
        try {
            if (file.exists()) {
                DaemonLoopbackAuth.writeFileInPlace(file, json);
                return;
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            if (!DaemonLoopbackAuth.writeFileInPlace(file, json)) return;
            Os.chmod(file.getAbsolutePath(), 0600);
            if (ownerUid > 0) {
                Os.chown(file.getAbsolutePath(), ownerUid, ownerUid);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed writing endpoint " + file.getAbsolutePath() + ": " + t.getMessage());
        }
    }

    private void closeTcpServerQuietly(ServerSocket server) {
        if (server == null) return;
        try {
            server.close();
        } catch (IOException ignored) {
        }
    }

    private void closeServerQuietly(LocalServerSocket server) {
        if (server == null) return;
        try {
            server.close();
        } catch (IOException ignored) {
        }
    }

    private void handleClient(LocalSocket client) {
        try (LocalSocket s = client) {
            Credentials cred = s.getPeerCredentials();
            int peerUid = cred != null ? cred.getUid() : -1;
            if (!isAuthorizedUid(peerUid)) {
                Log.w(TAG, "Rejected unauthorized socket peer uid=" + peerUid);
                return;
            }
            handleClientStream(new BufferedInputStream(s.getInputStream()), s.getOutputStream());
        } catch (Throwable t) {
            Log.w(TAG, "Client error: " + t.getMessage());
        }
    }

    private void handleTcpClient(Socket client) {
        try (Socket s = client) {
            s.setTcpNoDelay(true);
            s.setSoTimeout(3000);
            InputStream rawIn = new BufferedInputStream(s.getInputStream());
            OutputStream rawOut = s.getOutputStream();
            String authLine = DaemonCommandParser.readAsciiLine(rawIn, 256);
            if (!DaemonLoopbackAuth.verifyAuthLine(authLine, loopbackToken)) {
                Log.w(TAG, "Rejected unauthenticated loopback client");
                return;
            }
            rawOut.write((StageConstants.DAEMON_AUTH_OK + "\n").getBytes(StandardCharsets.UTF_8));
            rawOut.flush();
            s.setSoTimeout(0);
            handleClientStream(rawIn, rawOut);
        } catch (Throwable t) {
            Log.w(TAG, "Loopback client error: " + t.getMessage());
        }
    }

    void dispatchStreamCommand(String line, InputStream rawIn, OutputStream rawOut) throws IOException {
        String trimmed = line == null ? "" : line.trim();
        String upper = trimmed.toUpperCase();
        if (upper.startsWith("SNAPSHOT_BIN")) {
            captureService.handleSnapshotBin(trimmed, rawOut);
            return;
        }
        if (upper.startsWith("PREVIEW_STREAM")) {
            captureService.handlePreviewStream(trimmed, rawOut);
            return;
        }
        if (upper.startsWith("PREVIEW_H264")) {
            h264Service.handleH264Stream(trimmed, rawOut);
            return;
        }
        if (upper.startsWith("CAPTURE_RGBA_STREAM")) {
            FgaBridgeHelper.handleCaptureRgbaStream(displayPool, captureService, running, trimmed, rawIn, rawOut);
            return;
        }
        if (upper.startsWith("CAPTURE_RGBA")) {
            FgaBridgeHelper.handleCaptureRgba(displayPool, captureService, trimmed, rawOut);
            return;
        }
        if (upper.startsWith("INPUT_STREAM")) {
            inputService.handleInputStream(trimmed, rawIn);
            return;
        }
        String resp = handleCommand(trimmed);
        byte[] respBytes = (resp + "\n").getBytes(StandardCharsets.UTF_8);
        rawOut.write(respBytes);
        rawOut.flush();
    }

    void shutdownForService() {
        virtualAdbServer.shutdown();
        displayPool.unpinAllBridgeSlots();
        unstageAllTasks("shutdown");
        displayPool.releaseAll();
        releaseWakeLock();
        if (lastNotifiedStagedCount > 0) {
            sendStagedStatusToApp("{\"ok\":true,\"stagedTasks\":[]}");
            lastNotifiedStagedCount = 0;
            lastNotifiedStagedSig = "";
            lastNotifiedStagedAtMs = 0L;
        }
        running.set(false);
        closeTcpServerQuietly(tcpServerSocket);
        displayPool.shutdown();
    }

    void handleClientStream(InputStream rawIn, OutputStream rawOut) throws IOException {
        String line = DaemonCommandParser.readAsciiLine(rawIn, 65536);
        dispatchStreamCommand(line, rawIn, rawOut);
    }

    String handleCommand(String cmdLine) {
        try {
            if (cmdLine.isEmpty()) return errorJson("empty command");
            String[] parts = cmdLine.split("\\s+", 3);
            String op = parts[0].toUpperCase();
            switch (op) {
                case "PING":
                    return new JSONObject()
                            .put("ok", true)
                            .put("pid", Process.myPid())
                            .put("uid", Process.myUid())
                            .put("mode", shizukuMode ? "shizuku" : "root")
                            .put("apkPath", DAEMON_APK_PATH)
                            .toString();
                case "STATUS":
                    return buildStatusJson().toString();
                case "ENSURE_VD": {
                    StageConfig cfg = readConfig();
                    int id = displayPool.ensureVirtualDisplayForConfig(cfg, taskQuery);
                    return buildStatusJson().put("vdId", id).toString();
                }
                case "RELEASE_VD":
                    unstageAllTasks("released");
                    displayPool.releaseAll();
                    releaseWakeLock();
                    return buildStatusJson().toString();
                case "STAGE_TOP": {
                    int id = stageTopTaskOnDisplay0();
                    return buildStatusJson().put("stagedTaskId", id).toString();
                }
                case "STAGE_PKG": {
                    if (parts.length < 2) return errorJson("missing package");
                    int id = stagePackage(parts[1]);
                    return buildStatusJson().put("stagedTaskId", id).toString();
                }
                case "STAGE_TASK": {
                    if (parts.length < 2) return errorJson("missing taskId");
                    int tid = Integer.parseInt(parts[1]);
                    boolean onlyIfBackground = parts.length >= 3 && "bg".equalsIgnoreCase(parts[2]);
                    int id = stageTask(tid, onlyIfBackground);
                    return buildStatusJson().put("stagedTaskId", id).toString();
                }
                case "UNSTAGE": {
                    if (parts.length < 2) return errorJson("missing taskId");
                    int tid = Integer.parseInt(parts[1]);
                    unstageTask(tid, true);
                    return buildStatusJson().toString();
                }
                case "UNSTAGE_BG": {
                    if (parts.length < 2) return errorJson("missing taskId");
                    int tid = Integer.parseInt(parts[1]);
                    unstageTask(tid, false);
                    return buildStatusJson().toString();
                }
                case "UNSTAGE_ALL":
                    unstageAllTasks("unstaged");
                    return buildStatusJson().toString();
                case "REAP": {
                    int tid = parts.length >= 2 ? Integer.parseInt(parts[1]) : -1;
                    displayPool.reapReturnedTaskSlot(tid, taskQuery);
                    reconcileResourceAndMuteState(readConfig(), readDeviceBatteryInfo(), false, "returned");
                    syncWakeLock();
                    return buildStatusJson().toString();
                }
                case "MUTE_TASK": {
                    DaemonCommandParser.MuteTaskRequest req = DaemonCommandParser.parseMuteTask(cmdLine);
                    if (req == null) return errorJson("invalid MUTE_TASK args");
                    StageConfig cfg = readConfig();
                    List<StagedAudioMuteManager.TaskUidInfo> stagedUids = collectStagedUidInfos();
                    boolean ok = muteManager.setTaskMuted(req.taskId, req.muted, stagedUids, cfg);
                    return buildStatusJson().put("muted", req.muted).put("updated", ok).toString();
                }
                case "HISTORY":
                    return resourceMonitor.buildHistoryJson().toString();
                case "CLEAR_HISTORY":
                    resourceMonitor.clearHistory();
                    return new JSONObject().put("ok", true).toString();
                case "SAVE_CONFIG": {
                    String payload = cmdLine.length() > 11 ? cmdLine.substring(11).trim() : "";
                    if (!payload.startsWith("{")) return errorJson("invalid config json");
                    StageConfig cfg = StageConfig.Companion.fromJson(payload);
                    settingsBridge.updateConfigCache(cfg, payload);
                    try {
                        java.lang.Process p = new ProcessBuilder("settings", "put", "global", StageConstants.SETTING_CONFIG, payload)
                                .redirectErrorStream(true)
                                .start();
                        p.waitFor(2, TimeUnit.SECONDS);
                    } catch (Throwable t) {
                        Log.w(TAG, "SAVE_CONFIG settings put failed: " + t.getMessage());
                    }
                    reconcileResourceAndMuteState(cfg, readDeviceBatteryInfo(), false, null);
                    virtualAdbServer.reconfigure(cfg);
                    return buildStatusJson().toString();
                }
                case "SYNC_CONFIG": {
                    String payload = cmdLine.length() > 11 ? cmdLine.substring(11).trim() : "";
                    StageConfig cfg;
                    if (payload.startsWith("{")) {
                        cfg = StageConfig.Companion.fromJson(payload);
                        settingsBridge.updateConfigCache(cfg, payload);
                    } else {
                        cfg = settingsBridge.readConfig(true);
                    }
                    reconcileResourceAndMuteState(cfg, readDeviceBatteryInfo(), false, null);
                    virtualAdbServer.reconfigure(cfg);
                    return buildStatusJson().toString();
                }
                case "BLACKOUT": {
                    String mode = parts.length >= 2 ? parts[1].toLowerCase() : "toggle";
                    String action = "on".equals(mode)
                            ? StageConstants.ACTION_BLACKOUT_ON
                            : ("off".equals(mode) ? StageConstants.ACTION_BLACKOUT_OFF : StageConstants.ACTION_BLACKOUT_TOGGLE);
                    sendSystemBroadcast(action, "daemon_cmd");
                    return new JSONObject().put("ok", true).put("action", action).toString();
                }
                case "PREVIEW":
                    return buildPreviewJson().toString();
                case "INPUT_TAP": {
                    DaemonCommandParser.InputTapRequest req = DaemonCommandParser.parseInputTap(cmdLine);
                    if (req == null) return errorJson("invalid INPUT_TAP args");
                    boolean injected = inputService.injectTap(req.displayId, req.x, req.y);
                    return new JSONObject().put("ok", true).put("injected", injected).toString();
                }
                case "INPUT_KEY": {
                    DaemonCommandParser.InputKeyRequest req = DaemonCommandParser.parseInputKey(cmdLine);
                    if (req == null) return errorJson("invalid INPUT_KEY args");
                    boolean injected = inputService.injectKey(req.displayId, req.keyCode);
                    return new JSONObject().put("ok", true).put("injected", injected).toString();
                }
                case "ROTATE_VD": {
                    if (parts.length < 2) return errorJson("missing displayId");
                    int did = Integer.parseInt(parts[1]);
                    int rot = displayPool.toggleDisplayRotation(did);
                    return new JSONObject().put("ok", rot >= 0).put("displayId", did).put("rotation", rot).toString();
                }
                case "FIND_TASK":
                    return FgaBridgeHelper.findStagedTaskJson(displayPool, taskQuery, parts.length >= 2 ? parts[1].trim() : "").toString();
                case "BRIDGE_ENDPOINT":
                    return FgaBridgeHelper.buildEndpointJson(loopbackPort, loopbackToken, Process.myPid()).toString();
                case "PUBLISH_ENDPOINTS":
                    if (loopbackPort > 0 && loopbackToken != null) {
                        publishLoopbackEndpoints();
                        return new JSONObject().put("ok", true).put("port", loopbackPort).toString();
                    }
                    return errorJson("loopback unavailable");
                case "SHUTDOWN":
                    virtualAdbServer.shutdown();
                    displayPool.unpinAllBridgeSlots();
                    unstageAllTasks("shutdown");
                    displayPool.releaseAll();
                    releaseWakeLock();
                    if (lastNotifiedStagedCount > 0) {
                        sendStagedStatusToApp("{\"ok\":true,\"stagedTasks\":[]}");
                        lastNotifiedStagedCount = 0;
                        lastNotifiedStagedSig = "";
                        lastNotifiedStagedAtMs = 0L;
                    }
                    running.set(false);
                    closeServerQuietly(serverSocket);
                    closeTcpServerQuietly(tcpServerSocket);
                    clearLoopbackEndpoints();
                    return new JSONObject().put("ok", true).toString();
                default:
                    return errorJson("unknown command: " + op);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Command failed: " + cmdLine, t);
            return errorJson(t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private int stageTopTaskOnDisplay0() throws Exception {
        List<TaskSummary> tasks = queryTasksOnDisplay(0);
        for (TaskSummary t : tasks) {
            if (!t.isHome && !APP_PACKAGE.equals(t.packageName) && !"com.android.systemui".equals(t.packageName)) {
                return stageTask(t.taskId);
            }
        }
        return -1;
    }

    private int stagePackage(String pkg) throws Exception {
        List<TaskSummary> tasks = queryTasksOnDisplay(0);
        for (TaskSummary t : tasks) {
            if (pkg.equals(t.packageName)) {
                return stageTask(t.taskId);
            }
        }
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                if (pkg.equals(t.packageName)) {
                    syncWakeLock();
                    return t.taskId;
                }
            }
        }
        return -1;
    }

    private int stageTask(int taskId) throws Exception {
        return stageTask(taskId, false);
    }

    private int stageTask(int taskId, boolean onlyIfBackground) throws Exception {
        StageConfig cfg = readConfig();
        Boolean preferLandscape = null;
        String targetPkg = null;
        boolean visibleOnD0 = false;
        try {
            for (TaskSummary t : queryTasksOnDisplay(0)) {
                if (t.taskId == taskId) {
                    preferLandscape = t.isLandscape;
                    targetPkg = t.packageName;
                    visibleOnD0 = t.visible;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        if (onlyIfBackground && visibleOnD0) {
            Log.i(TAG, "Skipped stale auto-stage for #" + taskId + " (visible on D#0)");
            return -1;
        }
        StageConfig effectiveCfg = (targetPkg != null && !targetPkg.isEmpty())
                ? cfg.resolveConfigForPackage(targetPkg)
                : cfg;
        int targetVd = displayPool.allocateSlotForTask(taskId, effectiveCfg, preferLandscape, taskQuery);
        if (onlyIfBackground && isTaskVisibleOnDisplay0(taskId)) {
            displayPool.reapReturnedTaskSlot(taskId, taskQuery);
            Log.i(TAG, "Skipped stale auto-stage for #" + taskId + " after VD alloc; released D#" + targetVd);
            return -1;
        }
        moveRootTaskMethod.invoke(atm, taskId, targetVd);
        if (onlyIfBackground && !isTaskOnDisplay(taskId, targetVd)) {
            displayPool.reapReturnedTaskSlot(taskId, taskQuery);
            Log.i(TAG, "Auto-stage aborted for #" + taskId + "; released D#" + targetVd);
            return -1;
        }
        reconcileResourceAndMuteState(cfg, readDeviceBatteryInfo(), false, null);
        syncWakeLock();
        Log.i(TAG, "Staged task #" + taskId + " -> D#" + targetVd + " (preferLand=" + preferLandscape + ", active VDs=" + displayPool.snapshotSlots().size() + ")");
        return taskId;
    }

    private boolean isTaskVisibleOnDisplay0(int taskId) {
        try {
            for (TaskSummary t : queryTasksOnDisplay(0)) {
                if (t.taskId == taskId) {
                    return t.visible;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean isTaskOnDisplay(int taskId, int displayId) {
        try {
            for (TaskSummary t : queryTasksOnDisplay(displayId)) {
                if (t.taskId == taskId) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void moveTaskToDisplay0Bottom(int taskId) throws Exception {
        if (!shizukuMode) {
            try {
                moveRootTaskMethod.invoke(atm, taskId, StageConstants.DISPLAY_ID_RETURN_D0_BOTTOM);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "silent background return sentinel failed for #" + taskId + ", falling back: " + t.getMessage());
            }
        }
        if (moveRootTaskToBottomMethod != null) {
            try {
                moveRootTaskToBottomMethod.invoke(atm, taskId, 0);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "moveRootTaskToDisplayToBottom failed for #" + taskId + ", falling back: " + t.getMessage());
            }
        }
        moveRootTaskMethod.invoke(atm, taskId, 0);
    }

    private void unstageTask(int taskId, boolean bringToFront) throws Exception {
        boolean animatedReturn = false;
        if (bringToFront && startActivityFromRecentsMethod != null) {
            try {
                startActivityFromRecentsMethod.invoke(atm, taskId, null);
                boolean stillOnSlot = false;
                for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
                    try {
                        for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                            if (t.taskId == taskId) {
                                stillOnSlot = true;
                                break;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    if (stillOnSlot) break;
                }
                animatedReturn = !stillOnSlot;
            } catch (Throwable t) {
                Log.w(TAG, "startActivityFromRecents failed for unstage #" + taskId + ", falling back: " + t.getMessage());
            }
        }
        if (animatedReturn) {
            for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
                if (slot.ownerTaskId == taskId) {
                    slot.stagingDeadlineMs = 0L;
                }
            }
        } else {
            if (bringToFront) {
                moveRootTaskMethod.invoke(atm, taskId, 0);
            } else {
                moveTaskToDisplay0Bottom(taskId);
            }
            for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
                boolean empty = false;
                try {
                    empty = queryTasksOnDisplay(slot.displayId).isEmpty();
                } catch (Throwable ignored) {
                }
                if (slot.ownerTaskId == taskId || (slot.ownerTaskId > 0 && empty)) {
                    displayPool.releaseSlotIfPresent(slot.displayId);
                }
            }
        }
        reconcileResourceAndMuteState(readConfig(), readDeviceBatteryInfo(), false, "unstaged");
        syncWakeLock();
        Log.i(TAG, "Unstaged task #" + taskId + " -> D#0 (" + (bringToFront ? "animated=" + animatedReturn : "background=true") + ")");
    }

    private void unstageAllTasks(String reason) {
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            try {
                List<TaskSummary> staged = queryTasksOnDisplay(slot.displayId);
                for (TaskSummary t : staged) {
                    try {
                        moveTaskToDisplay0Bottom(t.taskId);
                    } catch (Throwable tr) {
                        Log.w(TAG, "Failed to move task #" + t.taskId + " back: " + tr.getMessage());
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "unstageAllTasks err on D#" + slot.displayId + ": " + t.getMessage());
            }
            displayPool.releaseSlotIfPresent(slot.displayId);
        }
        resourceMonitor.finalizeAllSessions(readDeviceBatteryInfo(), reason);
        muteManager.restoreAll();
        syncWakeLock();
    }

    private void syncWakeLock() {
        boolean need = false;
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            try {
                if (!queryTasksOnDisplay(slot.displayId).isEmpty()) {
                    need = true;
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        if (!need) {
            need = isBlackoutActiveFromBeacon();
        }
        if (need) {
            acquireWakeLock();
        } else {
            releaseWakeLock();
        }
    }

    private synchronized void acquireWakeLock() {
        if (wakeLock == null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VirtualStage:StageWake");
            wakeLock.setReferenceCounted(false);
        }
        if (!wakeLock.isHeld()) {
            wakeLock.acquire();
        }
    }

    private synchronized void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Throwable ignored) {
            }
        }
    }

    @SuppressLint("WrongConstant")
    private void sendSystemBroadcast(String action, String reason) {
        Intent intent = new Intent(action);
        intent.putExtra(StageConstants.EXTRA_REASON, reason);
        intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            android.os.Bundle opts = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
            systemContext.sendBroadcast(intent, null, opts);
        } else {
            systemContext.sendBroadcast(intent);
        }
    }

    @SuppressLint("WrongConstant")
    private void sendSafetyAlertToApp(String reason, int value, int count) {
        try {
            Intent intent = new Intent(StageConstants.ACTION_SAFETY_ALERT);
            intent.setPackage(APP_PACKAGE);
            intent.putExtra(StageConstants.EXTRA_REASON, reason);
            intent.putExtra(StageConstants.EXTRA_VALUE, value);
            intent.putExtra(StageConstants.EXTRA_COUNT, count);
            intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                android.os.Bundle opts = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
                systemContext.sendBroadcast(intent, null, opts);
            } else {
                systemContext.sendBroadcast(intent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "sendSafetyAlertToApp failed: " + t.getMessage());
        }
    }

    private void maybeBroadcastStagedStatus(
            List<TaskSummary> staged,
            StageConfig cfg,
            StageResourceMonitor.DeviceBatteryInfo battery
    ) {
        if (!cfg.getPersistentStageNotification() || staged.isEmpty()) {
            if (lastNotifiedStagedCount > 0) {
                sendStagedStatusToApp("{\"ok\":true,\"stagedTasks\":[]}");
                lastNotifiedStagedCount = 0;
                lastNotifiedStagedSig = "";
                lastNotifiedStagedAtMs = 0L;
            }
            return;
        }
        StringBuilder sig = new StringBuilder();
        for (TaskSummary t : staged) {
            boolean muted = muteManager.isMuted(t.uid, t.packageName);
            sig.append(t.taskId).append(':').append(t.displayId).append(':').append(muted).append(';');
        }
        String nextSig = sig.toString();
        long now = System.currentTimeMillis();
        boolean structureChanged = !nextSig.equals(lastNotifiedStagedSig);
        boolean periodicInteractive = powerManager.isInteractive() && (now - lastNotifiedStagedAtMs >= 5000L);
        if (!structureChanged && !periodicInteractive) {
            return;
        }
        try {
            JSONObject payload = new JSONObject()
                    .put("ok", true)
                    .put("batteryPercent", battery.percent)
                    .put("isCharging", battery.charging)
                    .put("stagedTasks", toJsonArray(staged, true));
            if (Float.isFinite(battery.tempC)) {
                payload.put("batteryTempC", battery.tempC);
            }
            sendStagedStatusToApp(payload.toString());
            lastNotifiedStagedCount = staged.size();
            lastNotifiedStagedSig = nextSig;
            lastNotifiedStagedAtMs = now;
        } catch (Throwable t) {
            Log.w(TAG, "maybeBroadcastStagedStatus failed: " + t.getMessage());
        }
    }

    @SuppressLint("WrongConstant")
    private void sendStagedStatusToApp(String payloadJson) {
        try {
            Intent intent = new Intent(StageConstants.ACTION_STAGED_STATUS);
            intent.setPackage(APP_PACKAGE);
            intent.putExtra(StageConstants.EXTRA_PAYLOAD, payloadJson);
            intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                android.os.Bundle opts = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
                systemContext.sendBroadcast(intent, null, opts);
            } else {
                systemContext.sendBroadcast(intent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "sendStagedStatusToApp failed: " + t.getMessage());
        }
    }

    private int countStagedTasks() {
        int count = 0;
        for (VirtualDisplayPool.StageSlot slot : displayPool.snapshotSlots()) {
            try {
                count += queryTasksOnDisplay(slot.displayId).size();
            } catch (Throwable ignored) {
            }
        }
        return count;
    }

    private void reconcileResourceAndMuteState(
            StageConfig cfg,
            StageResourceMonitor.DeviceBatteryInfo battery,
            boolean forceSample,
            String explicitEndReason
    ) {
        try {
            List<VirtualDisplayPool.StageSlot> activeSlots = displayPool.snapshotSlots();
            List<TaskSummary> staged = new ArrayList<>();
            for (VirtualDisplayPool.StageSlot slot : activeSlots) {
                long sf = slot.frameCount.get();
                for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                    t.slotFrames = sf;
                    staged.add(t);
                }
            }
            List<TaskSummary> d0 = queryTasksOnDisplay(0);
            reconcileWithTasks(staged, d0, cfg, battery, forceSample, explicitEndReason);
        } catch (Throwable t) {
            Log.w(TAG, "reconcileResourceAndMuteState failed: " + t.getMessage());
        }
    }

    private void reconcileWithTasks(
            List<TaskSummary> staged,
            List<TaskSummary> d0,
            StageConfig cfg,
            StageResourceMonitor.DeviceBatteryInfo battery,
            boolean forceSample,
            String explicitEndReason
    ) {
        List<StagedAudioMuteManager.TaskUidInfo> uidInfos = new ArrayList<>(staged.size());
        for (TaskSummary t : staged) {
            t.uid = resolveUid(t.packageName, t.userId);
            uidInfos.add(new StagedAudioMuteManager.TaskUidInfo(t.taskId, t.uid, t.packageName));
        }
        muteManager.syncStagedTasks(uidInfos, cfg);

        Set<Integer> d0Ids = new HashSet<>(d0.size());
        for (TaskSummary t : d0) {
            d0Ids.add(t.taskId);
        }
        List<StageResourceMonitor.TaskSampleInput> inputs = new ArrayList<>(staged.size());
        for (TaskSummary t : staged) {
            boolean muted = muteManager.isMuted(t.uid, t.packageName);
            inputs.add(new StageResourceMonitor.TaskSampleInput(t.taskId, t.packageName, t.userId, t.uid, t.slotFrames, muted));
        }
        resourceMonitor.sampleAndReconcile(inputs, d0Ids, battery, forceSample, explicitEndReason);
        maybeBroadcastStagedStatus(staged, cfg, battery);
    }

    private List<StagedAudioMuteManager.TaskUidInfo> collectStagedUidInfos() throws Exception {
        List<VirtualDisplayPool.StageSlot> activeSlots = displayPool.snapshotSlots();
        List<StagedAudioMuteManager.TaskUidInfo> out = new ArrayList<>();
        for (VirtualDisplayPool.StageSlot slot : activeSlots) {
            for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                int uid = resolveUid(t.packageName, t.userId);
                out.add(new StagedAudioMuteManager.TaskUidInfo(t.taskId, uid, t.packageName));
            }
        }
        return out;
    }

    private int resolveUid(String pkg, int userId) {
        if (pkg == null || pkg.isEmpty()) return -1;
        String key = userId + ":" + pkg;
        synchronized (uidCache) {
            Integer cached = uidCache.get(key);
            if (cached != null) return cached;
        }
        int uid = -1;
        try {
            PackageManager pm = systemContext.getPackageManager();
            if (userId != 0) {
                try {
                    Method m = PackageManager.class.getMethod("getPackageUidAsUser", String.class, int.class);
                    Object res = m.invoke(pm, pkg, userId);
                    if (res instanceof Integer) uid = (Integer) res;
                } catch (Throwable ignored) {
                }
            }
            if (uid <= 0) {
                uid = pm.getPackageUid(pkg, 0);
            }
        } catch (Throwable ignored) {
        }
        if (uid > 0) {
            synchronized (uidCache) {
                uidCache.put(key, uid);
            }
        }
        return uid;
    }

    private JSONObject buildStatusJson() throws Exception {
        displayPool.reapDeadSlots(taskQuery);
        StageConfig cfg = readConfig();
        StageResourceMonitor.DeviceBatteryInfo bat = readDeviceBatteryInfo();
        List<VirtualDisplayPool.StageSlot> activeSlots = displayPool.snapshotSlots();
        JSONArray vdIdsArr = new JSONArray();
        List<TaskSummary> staged = new ArrayList<>();
        int primaryVd = -1;
        for (VirtualDisplayPool.StageSlot slot : activeSlots) {
            if (primaryVd < 0) primaryVd = slot.displayId;
            vdIdsArr.put(slot.displayId);
            long sf = slot.frameCount.get();
            for (TaskSummary t : queryTasksOnDisplay(slot.displayId)) {
                t.slotFrames = sf;
                staged.add(t);
            }
        }
        List<TaskSummary> d0 = queryTasksOnDisplay(0);
        reconcileWithTasks(staged, d0, cfg, bat, true, null);

        JSONObject root = new JSONObject()
                .put("ok", true)
                .put("pid", Process.myPid())
                .put("uid", Process.myUid())
                .put("mode", shizukuMode ? "shizuku" : "root")
                .put("vdId", primaryVd)
                .put("vdIds", vdIdsArr)
                .put("vdCount", activeSlots.size())
                .put("frameCount", displayPool.getTotalFrameCount())
                .put("lastFrameMs", displayPool.getLastFrameMs())
                .put("wakeLockHeld", wakeLock != null && wakeLock.isHeld())
                .put("batteryPercent", bat.percent)
                .put("isCharging", bat.charging)
                .put("sessionHistoryCount", resourceMonitor.getHistoryCount())
                .put("inputReady", inputService.isReady())
                .put("inputBackend", inputService.getBackendName())
                .put("stagedTasks", toJsonArray(staged, true))
                .put("display0Tasks", toJsonArray(d0, false))
                .put("adbBridge", virtualAdbServer.buildStatusJson());
        if (Float.isFinite(bat.tempC)) {
            root.put("batteryTempC", bat.tempC);
        }
        if (Float.isFinite(bat.powerWatts)) {
            root.put("powerWatts", bat.powerWatts);
        }
        return root;
    }

    private JSONObject buildPreviewJson() throws Exception {
        List<VirtualDisplayPool.StageSlot> activeSlots = displayPool.snapshotSlots();
        int primaryVd = activeSlots.isEmpty() ? -1 : activeSlots.get(0).displayId;
        return new JSONObject()
                .put("ok", true)
                .put("vdId", primaryVd)
                .put("vdCount", activeSlots.size())
                .put("frameCount", displayPool.getTotalFrameCount());
    }

    private JSONArray toJsonArray(List<TaskSummary> tasks, boolean includeMetrics) throws Exception {
        JSONArray arr = new JSONArray();
        for (TaskSummary t : tasks) {
            JSONObject obj = new JSONObject()
                    .put("taskId", t.taskId)
                    .put("packageName", t.packageName)
                    .put("topActivity", t.topActivity)
                    .put("displayId", t.displayId)
                    .put("userId", t.userId)
                    .put("visible", t.visible)
                    .put("isRunning", t.isRunning)
                    .put("slotFrames", t.slotFrames);
            if (includeMetrics) {
                boolean muted = muteManager.isMuted(t.uid, t.packageName);
                obj.put("metrics", resourceMonitor.toMetricsJson(t.taskId, muted));
            }
            arr.put(obj);
        }
        return arr;
    }

    private List<TaskSummary> queryTasksOnDisplay(int displayId) throws Exception {
        List<?> raw = (List<?>) getTasksOnDisplayMethod.invoke(atm, displayId);
        List<TaskSummary> out = new ArrayList<>();
        if (raw == null) return out;
        for (Object obj : raw) {
            Class<?> c = obj.getClass();
            int taskId = c.getField("taskId").getInt(obj);
            int dId = c.getField("displayId").getInt(obj);
            int userId = 0;
            try {
                userId = c.getField("userId").getInt(obj);
            } catch (Throwable ignored) {
            }
            boolean visible = c.getField("visible").getBoolean(obj);
            boolean isRunning = c.getField("isRunning").getBoolean(obj);
            Object top = c.getField("topActivity").get(obj);
            String topStr = top != null ? top.toString() : "";
            String pkg = "";
            if (top != null) {
                pkg = (String) top.getClass().getMethod("getPackageName").invoke(top);
            }
            boolean isHome = false;
            Boolean isLandscape = null;
            try {
                Object cfg = c.getField("configuration").get(obj);
                int orient = cfg.getClass().getField("orientation").getInt(cfg);
                if (orient == 2) {
                    isLandscape = Boolean.TRUE;
                } else if (orient == 1) {
                    isLandscape = Boolean.FALSE;
                }
                Object winCfg = cfg.getClass().getField("windowConfiguration").get(cfg);
                int actType = (int) winCfg.getClass().getMethod("getActivityType").invoke(winCfg);
                isHome = (actType == 2 || actType == 3); // ACTIVITY_TYPE_HOME or RECENTS
                if (isLandscape == null) {
                    android.graphics.Rect bounds = (android.graphics.Rect) winCfg.getClass().getMethod("getBounds").invoke(winCfg);
                    if (bounds != null && !bounds.isEmpty()) {
                        isLandscape = bounds.width() > bounds.height();
                    }
                }
            } catch (Throwable ignored) {
            }
            if (!pkg.isEmpty()) {
                out.add(new TaskSummary(taskId, pkg, topStr, dId, userId, visible, isRunning, isHome, isLandscape));
            }
        }
        return out;
    }

    private static String errorJson(String msg) {
        try {
            return new JSONObject().put("ok", false).put("error", msg).toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"json\"}";
        }
    }

    static final class TaskSummary {
        final int taskId;
        final String packageName;
        final String topActivity;
        final int displayId;
        final int userId;
        final boolean visible;
        final boolean isRunning;
        final boolean isHome;
        final Boolean isLandscape;
        long slotFrames = 0L;
        int uid = -1;

        TaskSummary(int taskId, String packageName, String topActivity, int displayId, int userId, boolean visible, boolean isRunning, boolean isHome, Boolean isLandscape) {
            this.taskId = taskId;
            this.packageName = packageName;
            this.topActivity = topActivity;
            this.displayId = displayId;
            this.userId = userId;
            this.visible = visible;
            this.isRunning = isRunning;
            this.isHome = isHome;
            this.isLandscape = isLandscape;
        }
    }
}
