package com.rox.controller;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Orchestrates TvSetupWizard against AdbTransport, TvProvisioner, TvAiPlanner, TvBackupStore, and TvApi.
 * All blocking ADB/network/file operations run on a dedicated daemon worker thread so the UI never stalls.
 */
final class TvSetupController implements TvSetupWizard.Host {

    interface Callbacks {
        AiAssistant.Config loadAiConfig(String providerId);
        void saveAiConfig(String providerId, String key, String model, String localUrl);
        void showOllamaMeme(Runnable onAccepted);
        void onQuickHdmiUpdated(String inputName, String shortLabel);
        void requestMicPermission();
        boolean hasMicPermission();
        void onFinished(String tvIp, String token, boolean launchSimpleMode);
        void onToast(String message);
        default void onWizardClosed() {}
        default void requestScanQr(Consumer<Boolean> onPaired) {
            if (onPaired != null) onPaired.accept(false);
        }
    }

    private final Activity activity;
    private final SharedPreferences prefs;
    private final TvApi api;
    private final Callbacks cb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rox-tv-setup");
        t.setDaemon(true);
        return t;
    });

    private volatile TvProvisioner activeProvisioner;
    private volatile AdbTransport activeAdb;
    private volatile AdbMdnsDiscovery mdnsDiscovery;
    private volatile TvProfile lastProfile;
    private volatile TvPersonalizePlan lastPlan;
    private volatile String activeHost;
    private volatile int activePort = AdbTransport.DEFAULT_PORT;
    private volatile boolean applyOverlayActive;
    private volatile boolean disposed;

    TvSetupController(Activity activity, SharedPreferences prefs, TvApi api, Callbacks cb) {
        this.activity = activity;
        this.prefs = prefs;
        this.api = api;
        this.cb = cb;
        this.activeHost = api != null ? api.getHost() : "192.168.1.6";
        int savedPort = prefs.getInt("adb_port", AdbTransport.DEFAULT_PORT);
        this.activePort = (savedPort >= 1 && savedPort <= 65535) ? savedPort : AdbTransport.DEFAULT_PORT;
    }

    @Override
    public String initialHost() {
        String h = api != null ? api.getHost() : prefs.getString("host", "192.168.1.6");
        h = (h == null || h.trim().isEmpty()) ? "192.168.1.6" : h.trim();
        AdbTransport.Endpoint ep = AdbTransport.parseEndpoint(h, activePort);
        String hostOnly = ep.host.isEmpty() ? "192.168.1.6" : ep.host;
        return ep.port != AdbTransport.DEFAULT_PORT ? (hostOnly + ":" + ep.port) : hostOnly;
    }

    @Override
    public boolean hasExistingRollback() {
        try {
            return TvBackupStore.loadLatest(activity) != null;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public String savedAiProvider() {
        String p = prefs.getString("ai_provider", AiAssistant.PROV_GEMINI);
        return (p == null || p.trim().isEmpty()) ? AiAssistant.PROV_GEMINI : p.trim();
    }

    @Override
    public AiAssistant.Config loadAiConfig(String providerId) {
        return cb.loadAiConfig(providerId);
    }

    @Override
    public void saveAiConfig(String providerId, String key, String model, String localUrl) {
        cb.saveAiConfig(providerId, key, model, localUrl);
    }

    @Override
    public void onShowOllamaMeme(Runnable onAccepted) {
        cb.showOllamaMeme(onAccepted);
    }

    @Override
    public void findTv(Consumer<String> onFound, Consumer<String> onError) {
        final String hint = initialHost();
        worker.execute(() -> {
            try {
                String found = TvApi.discoverTv(activity.getApplicationContext(), hint);
                if (found != null && !found.trim().isEmpty()) {
                    main.post(() -> {
                        if (onFound != null) onFound.accept(found.trim());
                    });
                } else {
                    main.post(() -> {
                        if (onError != null) onError.accept("No TV found on port 8080 yet. Enter the TV IP manually and make sure ADB debugging is on.");
                    });
                }
            } catch (Exception e) {
                String msg = safeMsg(e, "Network scan failed. Enter the TV IP manually.");
                main.post(() -> {
                    if (onError != null) onError.accept(msg);
                });
            }
        });
    }

    @Override
    public void startProvision(String tvIp, int port, TvSetupWizard.ProgressSink sink) {
        AdbTransport.Endpoint ep = AdbTransport.parseEndpoint(tvIp, port);
        final String host = ep.host;
        final int targetPort = ep.port;
        activeHost = host;
        activePort = targetPort;
        if (host.isEmpty()) {
            postComplete(sink, new TvSetupWizard.ProvisionSummary(
                    false, "", "", "", 0, "", false, false,
                    new ArrayList<>(), new ArrayList<>(),
                    "TV IP address is empty.",
                    "Enter your TV's Wi-Fi IP address (Settings → Network) and try again."));
            return;
        }
        worker.execute(() -> {
            TvProvisioner prov = new TvProvisioner(activity.getApplicationContext());
            activeProvisioner = prov;
            AdbTransport adb = null;
            try {
                adb = openAdb(host, targetPort);
                activeAdb = adb;
                TvProvisioner.ProvisionResult res = prov.provision(
                        activity.getApplicationContext(),
                        adb,
                        new TvProvisioner.ProgressListener() {
                            @Override
                            public void onStep(int stepIdx, int totalSteps, String title, String detail, int percent) {
                                main.post(() -> sink.onStep(stepIdx, totalSteps, title, detail, percent));
                            }

                            @Override
                            public void onLog(String line) {
                                main.post(() -> sink.onLog(line));
                            }
                        });

                if (res.snapshot != null) {
                    lastProfile = toProfile(host, res.snapshot);
                }

                // If phone is not yet paired with the TV (or token invalid), trigger normal TV prompt cleanly
                if (res.ok) {
                    prefs.edit().putString("host", host).putString("tv_ip", host).putInt("adb_port", targetPort).apply();
                    if (api != null) {
                        api.setHost(host);
                        if (res.healthOk) {
                            ensurePairedIfNeeded(sink);
                        }
                    }
                }

                List<TvSetupWizard.UiApp> uiApps = new ArrayList<>();
                List<String> hdmi = new ArrayList<>();
                String release = "";
                int storageFreeMb = 0;
                if (res.snapshot != null) {
                    release = res.snapshot.androidRelease == null ? "" : res.snapshot.androidRelease;
                    storageFreeMb = res.snapshot.storageFreeMb;
                    if (res.snapshot.apps != null) {
                        for (TvProvisioner.AppEntry a : res.snapshot.apps) {
                            uiApps.add(new TvSetupWizard.UiApp(a.pkg, a.label, a.isSystem, a.isEnabled));
                        }
                    }
                    if (res.snapshot.hdmiInputs != null) hdmi.addAll(res.snapshot.hdmiInputs);
                }

                postComplete(sink, new TvSetupWizard.ProvisionSummary(
                        res.ok,
                        res.tvModel == null ? "" : res.tvModel,
                        res.abi == null ? "" : res.abi,
                        release,
                        res.ramMb,
                        storageFreeMb,
                        res.artifactSource == null ? "" : res.artifactSource,
                        res.tvdRunning,
                        res.healthOk,
                        uiApps,
                        hdmi,
                        res.error,
                        res.hint));
            } catch (Exception e) {
                postComplete(sink, new TvSetupWizard.ProvisionSummary(
                        false, "", "", "", 0, "", false, false,
                        new ArrayList<>(), new ArrayList<>(),
                        safeMsg(e, "Provisioning failed unexpectedly."),
                        "Verify Wi-Fi and ADB debugging on the TV, then tap Retry Setup."));
            } finally {
                closeQuietly(adb);
                if (activeAdb == adb) activeAdb = null;
                if (activeProvisioner == prov) activeProvisioner = null;
            }
        });
    }

    @Override
    public void cancelProvision() {
        TvProvisioner prov = activeProvisioner;
        if (prov != null) prov.cancel();
        AdbTransport adb = activeAdb;
        if (adb != null) {
            new Thread(() -> closeQuietly(adb), "rox-adb-cancel").start();
        }
    }

    @Override
    public void generatePlan(TvSetupWizard.PrefsInput input, TvSetupWizard.PlanSink sink) {
        worker.execute(() -> {
            try {
                main.post(() -> sink.onStatus(input != null && input.skipAi
                        ? "Building smart offline TV layout…"
                        : "Inspecting installed apps & asking AI…"));

                TvProfile profile = lastProfile;
                if (profile == null) {
                    // Best-effort live inspection if user skipped provisioning or re-opened directly
                    profile = inspectQuickFallback(activeHost, activePort);
                    if (profile != null) lastProfile = profile;
                }
                if (profile == null) {
                    profile = new TvProfile(activeHost, "Android TV", "", "armeabi-v7a", 28, "9",
                            1024, 300, 1024, "", new ArrayList<>(), new ArrayList<>(),
                            1f, 1f, 1f, "opportunistic", "");
                }

                TvAiPlanner.UserPrefs up = toUserPrefs(input);
                AiAssistant.Config aiCfg = null;
                if (input != null && !input.skipAi) {
                    String pid = input.aiProvider == null ? AiAssistant.PROV_GEMINI : input.aiProvider;
                    if (!AiAssistant.PROV_NONE.equals(pid)) {
                        saveAiConfig(pid,
                                input.aiKey == null ? "" : input.aiKey,
                                input.aiModel == null ? "" : input.aiModel,
                                input.aiLocalUrl == null ? "" : input.aiLocalUrl);
                        aiCfg = loadAiConfig(pid);
                    }
                }

                TvPersonalizePlan plan = TvAiPlanner.plan(aiCfg, profile, up);
                lastPlan = plan;
                TvSetupWizard.UiPlan uiPlan = toUiPlan(plan, profile);
                if (input != null && input.adBlockDns && input.dnsHost != null
                        && TvPersonalizePlan.isAllowedDnsHost(input.dnsHost.trim())
                        && !input.dnsHost.trim().isEmpty()) {
                    uiPlan.enableAdBlockDns = true;
                    uiPlan.privateDnsHost = input.dnsHost.trim();
                }
                main.post(() -> sink.onReady(uiPlan));
            } catch (Exception e) {
                String msg = safeMsg(e, "Couldn't generate personalization plan.");
                main.post(() -> sink.onError(msg));
            }
        });
    }

    @Override
    public void applyPlan(TvSetupWizard.UiPlan approvedUiPlan, TvSetupWizard.ApplySink sink) {
        worker.execute(() -> {
            AdbTransport adb = null;
            applyOverlayActive = false;
            try {
                final int total = 7;
                if (api != null && !api.getToken().isEmpty()) {
                    applyOverlayActive = true;
                }
                emitApply(sink, 0, total, "Saving rollback snapshot", "Capturing current TV settings for safe Undo…", 10);

                TvProfile profile = lastProfile;
                TvPersonalizePlan plan = fromUiPlan(approvedUiPlan, profile);
                lastPlan = plan;
                TvProvisioner prov = new TvProvisioner(activity.getApplicationContext());

                // Connect fresh ADB session (if available) to snapshot & apply system tweaks
                adb = openAdb(activeHost, activePort);
                boolean adbReady = false;
                try {
                    adb.connect(5000, 20000);
                    adbReady = true;
                    prefs.edit().putInt("adb_port", activePort).apply();
                    emitLog(sink, "ADB connected to " + activeHost + ":" + activePort);
                } catch (Exception e) {
                    emitLog(sink, "ADB unavailable during apply (" + safeMsg(e, "connection failed") + ") — will still apply launcher layout via HTTP if paired.");
                }

                // Capture previous launcher config over HTTP if paired
                JSONObject prevLauncherCfg = null;
                boolean hadPrevOverride = false;
                if (api != null && !api.getToken().isEmpty()) {
                    TvApi.ApiResponse cfgResp = api.getTvConfig();
                    if (cfgResp.code == 200 && cfgResp.json != null && cfgResp.json.optBoolean("ok", false)) {
                        hadPrevOverride = cfgResp.json.optBoolean("hasOverride", false);
                        prevLauncherCfg = cfgResp.json.optJSONObject("config");
                    }
                }

                float prevAnimWindow = 1f;
                float prevAnimTransition = 1f;
                float prevAnimAnimator = 1f;
                String prevDnsMode = "opportunistic";
                String prevDnsSpec = "";
                String prevHomeActivity = "";
                List<String> prevHomePackages = new ArrayList<>();
                if (profile != null) {
                    prevAnimWindow = profile.animWindow;
                    prevAnimTransition = profile.animTransition;
                    prevAnimAnimator = profile.animAnimator;
                    if (profile.privateDnsMode != null && !profile.privateDnsMode.trim().isEmpty()) {
                        prevDnsMode = profile.privateDnsMode;
                    }
                    prevDnsSpec = profile.privateDnsSpecifier == null ? "" : profile.privateDnsSpecifier;
                } else if (adbReady) {
                    try {
                        prevAnimWindow = parseScale(readLiveGlobalSetting(adb, "window_animation_scale"));
                        prevAnimTransition = parseScale(readLiveGlobalSetting(adb, "transition_animation_scale"));
                        prevAnimAnimator = parseScale(readLiveGlobalSetting(adb, "animator_duration_scale"));
                        String liveDnsMode = readLiveGlobalSetting(adb, "private_dns_mode");
                        String liveDnsSpec = readLiveGlobalSetting(adb, "private_dns_specifier");
                        if (!liveDnsMode.isEmpty()) prevDnsMode = liveDnsMode;
                        prevDnsSpec = liveDnsSpec;
                        emitLog(sink, "Captured live TV settings for rollback (anim="
                                + prevAnimWindow + "/" + prevAnimTransition + "/" + prevAnimAnimator
                                + ", dns=" + prevDnsMode + ").");
                    } catch (Exception e) {
                        adbReady = adb.isConnected();
                        emitLog(sink, "Couldn't read live TV settings for rollback ("
                                + safeMsg(e, "read failed") + "); using safe defaults.");
                    }
                }

                TvProvisioner.HomeState homeState = null;
                if (adbReady) {
                    try {
                        homeState = prov.readHomeState(adb);
                        prevHomeActivity = homeState.resolvedComponent;
                        prevHomePackages.addAll(homeState.competingPackages);
                        if (!homeState.isValidForDisable()) {
                            emitLog(sink, "HOME inventory invalid/incomplete; app disables will be blocked for safety.");
                        }
                        emitLog(sink, "Captured original HOME: "
                                + (prevHomeActivity.isEmpty() ? "(none)" : prevHomeActivity)
                                + " (competing launchers: " + prevHomePackages.size() + ").");
                    } catch (Exception e) {
                        emitLog(sink, "Couldn't capture HOME state for rollback: " + safeMsg(e, "read failed"));
                    }
                }

                // Build & atomically save rollback snapshot before modifying anything on TV
                List<String> plannedDisable = new ArrayList<>();
                if (homeState != null && homeState.isValidForDisable()) {
                    for (TvPersonalizePlan.DisableCandidate dc : plan.disableCandidates) {
                        if (dc.enabled && TvProvisioner.mayDisable(dc.pkg, homeState, profile)) {
                            plannedDisable.add(dc.pkg);
                        }
                    }
                }
                TvBackupStore.RollbackSnapshot snap = new TvBackupStore.RollbackSnapshot(
                        System.currentTimeMillis(),
                        activeHost,
                        activePort,
                        profile != null ? profile.model : "",
                        prevLauncherCfg,
                        hadPrevOverride,
                        prevAnimWindow,
                        prevAnimTransition,
                        prevAnimAnimator,
                        prevDnsMode,
                        prevDnsSpec,
                        plannedDisable,
                        prefs.getString("quick_input_name", "CCTV Viewer (NVR)"),
                        prefs.getString("quick_input_label", "CCTV"),
                        prevHomeActivity,
                        prevHomePackages);
                TvBackupStore.saveSnapshot(activity.getApplicationContext(), snap);
                emitLog(sink, "Saved rollback snapshot (" + plannedDisable.size() + " reversible app change(s)).");

                // Step 1: Apply TV launcher RuntimeConfig (HTTP live reload + ADB staging fallback)
                emitApply(sink, 1, total, "Updating TV launcher layout", "Applying dock order, columns, greeting & wallpaper…", 30);
                JSONObject launcherJson = plan.toLauncherConfigJson();
                TvDisplayConfig.addToPlan(launcherJson, prevLauncherCfg, Appearance.load(activity));
                boolean configApplied = false;
                if (api != null && !api.getToken().isEmpty()) {
                    TvApi.ApiResponse postResp = api.postTvConfig(launcherJson);
                    if (postResp.code == 200 && postResp.json != null && postResp.json.optBoolean("ok", false)) {
                        configApplied = true;
                        emitLog(sink, "Launcher config updated live via /api/config.");
                    } else {
                        emitLog(sink, "Live /api/config failed (HTTP " + postResp.code + "), falling back to ADB staging push.");
                    }
                }
                if (!configApplied && adbReady) {
                    prov.pushStagingRuntimeConfig(adb, launcherJson.toString());
                    adb.shell("am start -a android.intent.action.MAIN -c android.intent.category.HOME -p com.rox.controller.tv");
                    configApplied = true;
                    emitLog(sink, "Pushed runtime config via ADB staging file & reloaded Home.");
                }
                if (!configApplied) {
                    main.post(() -> sink.onDone(false,
                            "Couldn't reach the TV to apply launcher layout.",
                            "Keep ADB debugging on (or pair the phone first), then tap Apply again."));
                    return;
                }

                // Step 2: Apply validated safe system commands via ADB (animations, trim-caches, DNS, disable-user)
                List<String> cmds = TvBackupStore.buildApplyCommands(plan, profile, homeState);
                emitApply(sink, 2, total, "Applying safe optimizations",
                        adbReady ? ("Running " + cmds.size() + " validated TV setting(s)…") : "Skipping ADB system tweaks (no ADB link)",
                        55);
                int okCount = 0;
                if (adbReady) {
                    for (String cmd : cmds) {
                        if (!TvBackupStore.isSafeShellCommand(cmd)) {
                            emitLog(sink, "BLOCKED unsafe command: " + cmd);
                            continue;
                        }
                        if (cmd.startsWith("pm disable-user")) {
                            if (!cmd.startsWith("pm disable-user --user 0 ")) {
                                emitLog(sink, "BLOCKED malformed disable command: " + cmd);
                                continue;
                            }
                            String pkg = cmd.substring("pm disable-user --user 0 ".length()).trim();
                            if (!TvProvisioner.mayDisable(pkg, homeState, profile)) {
                                emitLog(sink, "BLOCKED protected/HOME/unverified package: " + pkg);
                                continue;
                            }
                        }
                        AdbTransport.ShellResult sr = adb.shell(cmd);
                        if (sr.isOk()) okCount++;
                        emitLog(sink, (sr.isOk() ? "OK " : "WARN(" + sr.exitCode + ") ") + cmd);
                    }
                }

                // Step 3: On-demand download & setup for optional apps (mrowser & Kodi) — non-fatal
                List<String> newlyInstalledOptional = new ArrayList<>();
                List<String> optionalWarnings = new ArrayList<>();
                String prevDefaultBrowser = "";
                TvProvisioner.OptionalInstallOutcome optRes = null;
                boolean wantMrowser = plan.installMrowser;
                boolean wantKodi = plan.installKodi;
                if ((wantMrowser || wantKodi) && adbReady) {
                    emitApply(sink, 3, total, "Setting up optional TV apps",
                            "Preparing browser & media explorer…", 65);
                    optRes = prov.installAndSetupOptionalApps(
                            activity.getApplicationContext(),
                            adb,
                            wantMrowser,
                            wantKodi,
                            new TvProvisioner.ProgressListener() {
                                @Override
                                public void onStep(int stepIdx, int totalSteps, String title, String detail, int percent) {
                                    emitApply(sink, 3, total, title, detail, Math.max(60, Math.min(75, 60 + (percent - 40) / 4)));
                                }

                                @Override
                                public void onLog(String line) {
                                    emitLog(sink, line);
                                }
                            });
                    newlyInstalledOptional.addAll(optRes.newlyInstalledPackages);
                    optionalWarnings.addAll(optRes.warnings);
                    prevDefaultBrowser = optRes.prevDefaultBrowser == null ? "" : optRes.prevDefaultBrowser;
                    if (!newlyInstalledOptional.isEmpty() || !prevDefaultBrowser.isEmpty()) {
                        TvBackupStore.RollbackSnapshot optSnap = new TvBackupStore.RollbackSnapshot(
                                snap.timestampMs,
                                snap.tvHost,
                                snap.tvPort,
                                snap.tvModel,
                                snap.previousLauncherConfig,
                                snap.hadPreviousLauncherOverride,
                                snap.prevAnimWindow,
                                snap.prevAnimTransition,
                                snap.prevAnimAnimator,
                                snap.prevDnsMode,
                                snap.prevDnsSpecifier,
                                plannedDisable,
                                snap.prevQuickHdmiInput,
                                snap.prevQuickHdmiName,
                                snap.prevHomeActivity,
                                snap.prevHomePackages,
                                newlyInstalledOptional,
                                prevDefaultBrowser);
                        TvBackupStore.saveSnapshot(activity.getApplicationContext(), optSnap);
                        emitLog(sink, "Updated rollback snapshot with " + newlyInstalledOptional.size()
                                + " newly installed optional app(s).");
                    }
                } else {
                    emitApply(sink, 3, total, "Optional TV apps skipped",
                            (wantMrowser || wantKodi) ? "Reconnect ADB to install optional TV apps" : "No optional apps selected",
                            65);
                }

                // Step 4: Non-destructive default HOME launcher request (other launchers stay enabled)
                TvProvisioner.DefaultHomeResult homeRes = null;
                boolean wantDefaultHome = approvedUiPlan == null || approvedUiPlan.setDefaultHome;
                if (wantDefaultHome && adbReady) {
                    emitApply(sink, 4, total, "Setting default Home launcher",
                            "Requesting Rox Launcher as Home (other launchers stay enabled)…", 80);
                    homeRes = prov.activateDefaultHome(adb, new TvProvisioner.ProgressListener() {
                        @Override
                        public void onStep(int stepIdx, int totalSteps, String title, String detail, int percent) {
                        }

                        @Override
                        public void onLog(String line) {
                            emitLog(sink, line);
                        }
                    });
                } else {
                    emitApply(sink, 4, total, "Default Home unchanged",
                            wantDefaultHome ? "Reconnect ADB to switch default Home launcher" : "Keeping existing TV launcher as default",
                            80);
                }

                // Step 5: Save Quick HDMI toggle and voice language preferences locally on this phone
                emitApply(sink, 5, total, "Syncing remote shortcuts", "Updating Quick HDMI toggle & preferences…", 92);
                prefs.edit().putString("voice_lang", plan.voiceLang).apply();
                if (plan.quickHdmiInput != null && !plan.quickHdmiInput.isEmpty()
                        && plan.quickHdmiName != null && !plan.quickHdmiName.isEmpty()) {
                    String inName = plan.quickHdmiInput;
                    String shortLbl = plan.quickHdmiName;
                    main.post(() -> cb.onQuickHdmiUpdated(inName, shortLbl));
                    emitLog(sink, "Quick HDMI toggle synced: " + shortLbl + " -> " + inName);
                }

                // Step 6: Done!
                String homeNote = "";
                if (homeRes != null) {
                    homeNote = homeRes.ok
                            ? ", default Home verified"
                            : ", default Home unchanged (" + homeRes.message + ")";
                }
                String optNote = "";
                if (optRes != null) {
                    List<String> ready = new ArrayList<>();
                    if (optRes.mrowserReady) ready.add("mrowser");
                    if (optRes.kodiReady) ready.add("Kodi");
                    if (!ready.isEmpty()) {
                        optNote = ", optional apps ready: " + String.join(" & ", ready);
                    }
                    if (!optionalWarnings.isEmpty()) {
                        optNote += " (" + optionalWarnings.size() + " warning(s): "
                                + String.join("; ", optionalWarnings) + ")";
                    }
                }
                String summary = "Applied layout (" + plan.dockPackages.size() + " dock apps"
                        + (adbReady ? (", " + okCount + "/" + cmds.size() + " optimizations") : "")
                        + homeNote
                        + optNote
                        + "). Rollback saved for one-tap Undo.";
                emitApply(sink, 6, total, "All set!", summary, 100);
                main.post(() -> sink.onDone(true, summary, null));
            } catch (Exception e) {
                String msg = safeMsg(e, "Failed while applying TV settings.");
                emitLog(sink, "ERROR: " + msg);
                main.post(() -> sink.onDone(false, msg,
                        "Your previous settings were saved. You can Retry or tap Undo TV Changes."));
            } finally {
                if (applyOverlayActive && api != null) {
                    applyOverlayActive = false;
                    api.clearOverlay();
                }
                closeQuietly(adb);
            }
        });
    }

    @Override
    public void openBloatScanner(String tvIp, int adbPort, Runnable onApplied) {
        String h = (tvIp == null || tvIp.trim().isEmpty()) ? activeHost : tvIp.trim();
        int p = (adbPort >= 1 && adbPort <= 65535) ? adbPort : activePort;
        AiAssistant.Config aiCfg = cb.loadAiConfig(savedAiProvider());
        TvBloatScannerDialog.show(activity, new UiKit.Colors(activity), prefs, h, p, aiCfg, onApplied);
    }

    @Override
    public void undoLastChanges(TvSetupWizard.ApplySink sink) {
        worker.execute(() -> {
            AdbTransport adb = null;
            try {
                TvBackupStore.RollbackSnapshot snap = TvBackupStore.loadLatest(activity.getApplicationContext());
                if (snap == null) {
                    main.post(() -> sink.onDone(false, "No rollback snapshot found.",
                            "Undo becomes available after applying a setup plan."));
                    return;
                }
                final int total = 3;
                emitApply(sink, 0, total, "Restoring TV settings", "Loading rollback snapshot from " + snap.tvModel + "…", 20);

                String host = snap.tvHost == null || snap.tvHost.isEmpty() ? activeHost : snap.tvHost;
                int targetPort = (snap.tvPort >= 1 && snap.tvPort <= 65535) ? snap.tvPort : activePort;

                // When restoring a non-Rox Home, disarm Keep Rox as Home on the matching paired TV first.
                boolean restoringOtherHome = snap.prevHomeActivity != null
                        && !snap.prevHomeActivity.isEmpty()
                        && !snap.prevHomeActivity.startsWith(TvPersonalizePlan.LAUNCHER_PKG + "/");
                if (restoringOtherHome) {
                    TvApi peer = api == null ? null : api.pairedSnapshot();
                    if (peer == null || !peer.getHost().equals(TvApi.cleanHost(host))) {
                        main.post(() -> sink.onDone(false,
                                "Turn off Keep Rox as Home on the TV before restoring another Home.",
                                "Rollback snapshot was preserved. Turn it off on the TV and retry Undo."));
                        return;
                    }
                    TvApi.ApiResponse offResp = peer.setWatchdog(false);
                    boolean offConfirmed = offResp.code == 404
                            || (offResp.code == 200 && offResp.json != null
                            && Boolean.FALSE.equals(offResp.json.opt("enabled"))
                            && !"sync_pending".equals(offResp.json.optString("status")));
                    if (!offConfirmed) {
                        main.post(() -> sink.onDone(false,
                                "Could not confirm Keep Rox as Home is off on the TV.",
                                "Rollback snapshot was preserved. Turn it off on the TV and retry Undo."));
                        return;
                    }
                    emitLog(sink, offResp.code == 404
                            ? "TV launcher predates Home watchdog; continuing Undo."
                            : "Confirmed Keep Rox as Home is OFF on TV.");
                }

                adb = openAdb(host, targetPort);
                boolean adbReady = false;
                try {
                    adb.connect(5000, 20000);
                    adbReady = true;
                    emitLog(sink, "ADB connected to " + host + ":" + targetPort);
                } catch (Exception e) {
                    emitLog(sink, "ADB unavailable during Undo: " + safeMsg(e, "connection failed"));
                }

                List<String> undoCmds = TvBackupStore.buildUndoCommands(snap);
                int okCount = 0;
                if (adbReady) {
                    for (String cmd : undoCmds) {
                        if (!TvBackupStore.isSafeShellCommand(cmd)) continue;
                        AdbTransport.ShellResult sr = adb.shell(cmd);
                        if (!sr.isOk() && cmd.startsWith("cmd package set-home-activity ")
                                && !cmd.startsWith("cmd package set-home-activity --user 0 ")) {
                            String retryCmd = "cmd package set-home-activity --user 0 "
                                    + cmd.substring("cmd package set-home-activity ".length());
                            if (TvBackupStore.isSafeShellCommand(retryCmd)) {
                                AdbTransport.ShellResult retryRes = adb.shell(retryCmd);
                                if (retryRes.isOk()) okCount++;
                                emitLog(sink, (retryRes.isOk() ? "OK " : "WARN ") + retryCmd);
                                continue;
                            }
                        }
                        if (!sr.isOk() && cmd.startsWith("cmd role add-role-holder android.app.role.BROWSER ")) {
                            String prevPkg = cmd.substring("cmd role add-role-holder android.app.role.BROWSER ".length()).trim();
                            String retryCmd = "cmd package set-default-browser " + prevPkg;
                            if (TvPersonalizePlan.isValidPackageName(prevPkg) && TvBackupStore.isSafeShellCommand(retryCmd)) {
                                AdbTransport.ShellResult retryRes = adb.shell(retryCmd);
                                if (retryRes.isOk()) okCount++;
                                emitLog(sink, (retryRes.isOk() ? "OK " : "WARN ") + retryCmd);
                                continue;
                            }
                        }
                        if (sr.isOk()) okCount++;
                        emitLog(sink, (sr.isOk() ? "OK " : "WARN ") + cmd);
                    }
                }

                emitApply(sink, 1, total, "Restoring launcher layout", "Reverting dock, grid & wallpaper settings…", 65);
                if (api != null && !api.getToken().isEmpty()) {
                    if (snap.hadPreviousLauncherOverride && snap.previousLauncherConfig != null) {
                        api.postTvConfig(snap.previousLauncherConfig);
                        emitLog(sink, "Restored previous /api/config override.");
                    } else {
                        api.resetTvConfig();
                        emitLog(sink, "Reset TV launcher to config.xml defaults via /api/config/reset.");
                    }
                } else if (adbReady && snap.hadPreviousLauncherOverride && snap.previousLauncherConfig != null) {
                    new TvProvisioner(activity.getApplicationContext())
                            .pushStagingRuntimeConfig(adb, snap.previousLauncherConfig.toString());
                }

                if (adbReady) {
                    if (!snap.prevHomeActivity.isEmpty()
                            && !snap.prevHomeActivity.startsWith(TvPersonalizePlan.LAUNCHER_PKG + "/")
                            && TvPersonalizePlan.isValidComponentName(snap.prevHomeActivity)) {
                        String launchHome = "am start -a android.intent.action.MAIN -c android.intent.category.HOME -n "
                                + snap.prevHomeActivity;
                        if (TvBackupStore.isSafeShellCommand(launchHome)) {
                            AdbTransport.ShellResult lr = adb.shell(launchHome);
                            emitLog(sink, (lr.isOk() ? "OK " : "WARN ") + launchHome);
                        }
                    } else if (api == null || api.getToken().isEmpty()) {
                        adb.shell("am start -a android.intent.action.MAIN -c android.intent.category.HOME -p com.rox.controller.tv");
                    }
                }

                if (snap.prevQuickHdmiInput != null && !snap.prevQuickHdmiInput.isEmpty()
                        && snap.prevQuickHdmiName != null && !snap.prevQuickHdmiName.isEmpty()) {
                    String prevIn = snap.prevQuickHdmiInput;
                    String prevLbl = snap.prevQuickHdmiName;
                    main.post(() -> cb.onQuickHdmiUpdated(prevIn, prevLbl));
                }

                String msg = "Restored TV launcher"
                        + (adbReady ? (" and " + okCount + "/" + undoCmds.size() + " system settings.") : " layout (reconnect ADB to re-enable apps/DNS).");
                emitApply(sink, 2, total, "Undo complete", msg, 100);
                main.post(() -> sink.onDone(true, msg, null));
            } catch (Exception e) {
                String msg = safeMsg(e, "Undo failed.");
                main.post(() -> sink.onDone(false, msg, "Make sure the TV is awake with ADB enabled and try Undo again."));
            } finally {
                if (applyOverlayActive && api != null) {
                    applyOverlayActive = false;
                    api.clearOverlay();
                }
                closeQuietly(adb);
            }
        });
    }

    @Override
    public void exportProfile(TvSetupWizard.UiPlan uiPlan, Consumer<String> onResult) {
        worker.execute(() -> {
            try {
                TvProfile profile = lastProfile;
                TvPersonalizePlan plan = fromUiPlan(uiPlan, profile);
                String json = TvBackupStore.exportProfileJson(profile, plan);
                main.post(() -> {
                    if (disposed || activity.isFinishing() || activity.isDestroyed()) return;
                    PhoneDiagnostics.preview(activity, "Export TV profile",
                            "Includes app lists and personal layout choices. Review before saving and copying.",
                            json, null)
                            .setPositiveButton("Save & copy", (d, w) -> saveProfile(json, onResult))
                            .show();
                });
            } catch (Exception e) {
                String msg = "Export failed: " + safeMsg(e, "storage error");
                main.post(() -> {
                    if (onResult != null) onResult.accept(msg);
                });
            }
        });
    }

    private void saveProfile(String json, Consumer<String> onResult) {
        if (disposed) return;
        worker.execute(() -> {
            try {
                File saved = TvBackupStore.saveProfileExport(activity.getApplicationContext(), json);
                main.post(() -> {
                    if (disposed || activity.isFinishing() || activity.isDestroyed()) return;
                    DiagnosticShare.copy(activity, "Rox TV Profile", json);
                    if (onResult != null) onResult.accept("Saved " + saved.getName());
                });
            } catch (Exception e) {
                main.post(() -> cb.onToast("Could not save TV profile"));
            }
        });
    }

    @Override
    public void requestMicPermission() {
        cb.requestMicPermission();
    }

    @Override
    public boolean hasMicPermission() {
        return cb.hasMicPermission();
    }

    @Override
    public void onWizardClosed() {
        cb.onWizardClosed();
    }

    @Override
    public void probeRemoteHttp(String tvIp, Consumer<Boolean> onResult) {
        AdbTransport.Endpoint ep = AdbTransport.parseEndpoint(tvIp, activePort);
        final String host = ep.host;
        if (host.isEmpty()) {
            main.post(() -> {
                if (onResult != null) onResult.accept(false);
            });
            return;
        }
        Thread t = new Thread(() -> {
            boolean reachable = false;
            try {
                reachable = TvApi.probeTv(host, 1500, 2500);
            } catch (Throwable ignored) {
            }
            final boolean ok = reachable;
            main.post(() -> {
                if (!disposed && onResult != null) onResult.accept(ok);
            });
        }, "rox-http-probe");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void connectDirectToRemote(String tvIp, Consumer<String> onLog, Consumer<Boolean> onDone) {
        AdbTransport.Endpoint ep = AdbTransport.parseEndpoint(tvIp, activePort);
        final String host = ep.host;
        final int port = ep.port;
        if (host.isEmpty() || api == null) {
            main.post(() -> {
                if (onDone != null) onDone.accept(false);
            });
            return;
        }
        cancelProvision();
        activeHost = host;
        activePort = port;
        api.setHost(host);
        Thread t = new Thread(() -> {
            Consumer<String> logger = msg -> main.post(() -> {
                if (!disposed && onLog != null) onLog.accept(msg);
            });
            boolean ok = false;
            try {
                ok = ensurePairedIfNeeded(logger);
                if (ok) {
                    prefs.edit()
                            .putString("host", host)
                            .putString("tv_ip", host)
                            .putInt("adb_port", port)
                            .putBoolean("setup_done", true)
                            .apply();
                }
            } catch (Exception e) {
                logger.accept("Direct pairing failed: " + safeMsg(e, "connection error"));
            }
            final boolean paired = ok;
            main.post(() -> {
                if (!disposed && onDone != null) onDone.accept(paired);
            });
        }, "rox-direct-pair");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void scanQrToPair(Consumer<Boolean> onDone) {
        cancelProvision();
        cb.requestScanQr(ok -> main.post(() -> {
            if (!disposed && onDone != null) onDone.accept(Boolean.TRUE.equals(ok));
        }));
    }

    @Override
    public void onWizardFinished(String tvIp, boolean launchSimpleMode) {
        if (tvIp != null && !tvIp.trim().isEmpty()) {
            AdbTransport.Endpoint ep = AdbTransport.parseEndpoint(tvIp, activePort);
            if (!ep.host.isEmpty()) {
                activeHost = ep.host;
                activePort = ep.port;
                if (api != null) api.setHost(activeHost);
                prefs.edit().putString("host", activeHost).putString("tv_ip", activeHost).putInt("adb_port", activePort).apply();
            }
        }
        prefs.edit().putBoolean("setup_done", true).apply();
        String tok = api != null ? api.getToken() : SecureKeyStore.getSecret(prefs, "token");
        dispose();
        cb.onFinished(activeHost, tok, launchSimpleMode);
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        cancelProvision();
        worker.shutdownNow();
    }

    // ------------------------------------------------------------ helpers

    private boolean ensurePairedIfNeeded(TvSetupWizard.ProgressSink sink) {
        return ensurePairedIfNeeded(msg -> main.post(() -> sink.onLog(msg)));
    }

    private boolean ensurePairedIfNeeded(Consumer<String> log) {
        if (api == null) return false;
        // Check existing token first so re-running setup never wipes or re-prompts valid pairings
        if (!api.getToken().isEmpty()) {
            TvApi.ApiResponse chk = api.state();
            if (chk.code == 200) {
                if (log != null) log.accept("Existing pairing token verified — keeping saved pairing.");
                return true;
            }
        }
        if (log != null) log.accept("Requesting pairing prompt on TV (tap Allow with your remote)…");
        TvApi.ApiResponse pairRes = api.pair();
        if (pairRes.code != 200 || pairRes.json == null || !pairRes.json.optBoolean("ok", false)) {
            if (log != null) log.accept("Pairing skipped (" + pairRes.message() + ") — you can pair right after setup.");
            return false;
        }
        String id = pairRes.json.optString("id", "");
        if (id.isEmpty()) return false;
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline && !disposed) {
            try { Thread.sleep(1200); } catch (InterruptedException ie) { return false; }
            TvApi.ApiResponse st = api.pairStatus(id);
            if (st.json != null && st.json.optBoolean("waiting", false)) continue;
            if (st.isOk() && st.json.has("token")) {
                String tok = st.json.optString("token", "");
                if (!tok.isEmpty()) {
                    api.setToken(tok);
                    SecureKeyStore.putSecret(prefs, "token", tok);
                    if (log != null) log.accept("Paired phone with TV.");
                    return true;
                }
            }
            if (st.code == 200 && st.json != null && !st.isOk()) {
                if (log != null) log.accept("TV pairing stopped: " + st.message());
                return false;
            }
        }
        if (log != null) log.accept("Pairing timed out — you can tap Allow on TV and retry.");
        return false;
    }

    private TvProfile inspectQuickFallback(String host, int port) {
        AdbTransport adb = null;
        try {
            adb = openAdb(host, port);
            adb.connect(4000, 10000);
            TvProvisioner.TvSnapshot snap = new TvProvisioner(activity.getApplicationContext()).inspectTv(adb, null);
            return snap != null ? toProfile(host, snap) : null;
        } catch (Exception ignored) {
            return null;
        } finally {
            closeQuietly(adb);
        }
    }

    static TvProfile toProfile(String host, TvProvisioner.TvSnapshot s) {
        List<TvProfile.AppItem> apps = new ArrayList<>();
        if (s.apps != null) {
            for (TvProvisioner.AppEntry a : s.apps) {
                apps.add(new TvProfile.AppItem(a.pkg, a.label, a.isSystem, a.isEnabled));
            }
        }
        return new TvProfile(host, s.model, s.manufacturer, s.abi, s.sdkInt, s.androidRelease,
                s.ramTotalMb, s.ramAvailMb, s.storageFreeMb, s.homePkg, apps, s.hdmiInputs,
                parseScale(s.animWindow), parseScale(s.animTransition), parseScale(s.animAnimator),
                s.privateDnsMode, s.privateDnsSpecifier);
    }

    private static String readLiveGlobalSetting(AdbTransport adb, String key) throws Exception {
        AdbTransport.ShellResult sr = adb.shell("settings get global " + key);
        if (sr == null || !sr.isOk()) return "";
        String val = sr.output == null ? "" : sr.output.trim();
        return "null".equalsIgnoreCase(val) ? "" : val;
    }

    private static float parseScale(String raw) {
        if (raw == null || raw.trim().isEmpty() || "null".equalsIgnoreCase(raw.trim())) return 1f;
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException ignored) {
            return 1f;
        }
    }

    private static TvAiPlanner.UserPrefs toUserPrefs(TvSetupWizard.PrefsInput in) {
        if (in == null) return TvAiPlanner.UserPrefs.defaults();
        return new TvAiPlanner.UserPrefs(
                in.preset == null ? "minimal" : in.preset,
                in.greetingName == null ? "" : in.greetingName,
                in.voiceLang == null ? "en" : in.voiceLang,
                in.columns,
                in.useWallpaper,
                in.wallpaperSeconds,
                in.showRecentlyWatched,
                in.optimizeDebloat,
                in.adBlockDns,
                in.quickHdmiInput == null ? "" : in.quickHdmiInput,
                in.quickHdmiName == null ? "" : in.quickHdmiName);
    }

    private static TvSetupWizard.UiPlan toUiPlan(TvPersonalizePlan p, TvProfile profile) {
        TvSetupWizard.UiPlan u = new TvSetupWizard.UiPlan();
        u.source = p.source;
        u.summary = p.summary;
        u.greetingName = p.greetingName;
        u.columns = p.columns;
        u.dockColumns = p.dockColumns;
        u.dockPackages = new ArrayList<>(p.dockPackages);
        u.hiddenPackages = new ArrayList<>(p.hiddenPackages);
        u.showRecentlyWatched = p.showRecentlyWatched;
        u.useWallpaper = p.useWallpaper;
        u.wallpaperSeconds = p.wallpaperSeconds;
        u.animScale = p.animScale;
        u.trimCaches = p.trimCaches;
        u.enableAdBlockDns = p.enableAdBlockDns;
        u.privateDnsHost = p.privateDnsHost;
        u.quickHdmiInput = p.quickHdmiInput;
        u.quickHdmiName = p.quickHdmiName;
        u.voiceLang = p.voiceLang;
        u.installMrowser = p.installMrowser;
        u.installKodi = p.installKodi;
        u.mrowserAlreadyInstalled = profile != null && profile.hasInstalled(TvPersonalizePlan.MROWSER_PKG);
        u.kodiAlreadyInstalled = profile != null && profile.hasInstalled(TvPersonalizePlan.KODI_PKG);
        u.storageFreeMb = profile != null ? profile.storageFreeMb : 0;
        u.lowStorageForKodi = TvPersonalizePlan.isLowStorageForKodi(profile);
        u.rejectedNotes = new ArrayList<>(p.rejectedNotes);
        u.disableItems = new ArrayList<>();
        for (TvPersonalizePlan.DisableCandidate dc : p.disableCandidates) {
            boolean locked = TvPersonalizePlan.isProtectedPackage(dc.pkg, profile);
            u.disableItems.add(new TvSetupWizard.UiDisableItem(
                    dc.pkg, dc.label, dc.reason, dc.risk, !locked && dc.enabled, locked));
        }
        Map<String, String> labels = new LinkedHashMap<>();
        if (profile != null && profile.apps != null) {
            for (TvProfile.AppItem a : profile.apps) {
                labels.put(a.pkg, a.label);
            }
        }
        u.appLabels = labels;
        return u;
    }

    private static TvPersonalizePlan fromUiPlan(TvSetupWizard.UiPlan u, TvProfile profile) {
        if (u == null) {
            return new TvPersonalizePlan("heuristic", "", "", 4, 6,
                    new ArrayList<>(), new ArrayList<>(), false, true, 30,
                    1f, false, false, "", "", "", "en",
                    new ArrayList<>(), new ArrayList<>());
        }
        List<String> dock = new ArrayList<>();
        if (u.dockPackages != null) {
            for (String pkg : u.dockPackages) {
                if (TvPersonalizePlan.isValidPackageName(pkg) && !dock.contains(pkg) && dock.size() < 12) {
                    dock.add(pkg);
                }
            }
        }
        List<String> hidden = new ArrayList<>();
        if (u.hiddenPackages != null) {
            for (String pkg : u.hiddenPackages) {
                if (TvPersonalizePlan.isValidPackageName(pkg) && !dock.contains(pkg)
                        && !hidden.contains(pkg) && hidden.size() < 64) {
                    hidden.add(pkg);
                }
            }
        }
        String dns = u.privateDnsHost == null ? "" : u.privateDnsHost.trim();
        String safeDns = (u.enableAdBlockDns && TvPersonalizePlan.isAllowedDnsHost(dns) && !dns.isEmpty())
                ? dns : (u.enableAdBlockDns ? TvPersonalizePlan.DNS_ADGUARD : "");
        List<TvPersonalizePlan.DisableCandidate> disables = new ArrayList<>();
        if (u.disableItems != null) {
            for (TvSetupWizard.UiDisableItem item : u.disableItems) {
                if (item == null || !TvPersonalizePlan.isValidPackageName(item.pkg)) continue;
                boolean locked = item.locked || TvPersonalizePlan.isProtectedPackage(item.pkg, profile);
                disables.add(new TvPersonalizePlan.DisableCandidate(
                        item.pkg, item.label, item.reason, !locked && item.selected, item.risk));
            }
        }
        return new TvPersonalizePlan(
                u.source == null ? "heuristic" : u.source,
                u.summary,
                u.greetingName,
                u.columns,
                u.dockColumns,
                dock,
                hidden,
                u.showRecentlyWatched,
                u.useWallpaper,
                u.wallpaperSeconds,
                u.animScale,
                u.trimCaches,
                u.enableAdBlockDns,
                safeDns,
                u.quickHdmiInput,
                u.quickHdmiName,
                u.voiceLang,
                u.installMrowser,
                u.installKodi,
                disables,
                u.rejectedNotes);
    }

    private void postComplete(TvSetupWizard.ProgressSink sink, TvSetupWizard.ProvisionSummary summary) {
        main.post(() -> sink.onComplete(summary));
    }

    private void emitApply(TvSetupWizard.ApplySink sink, int idx, int total, String label, String detail, int pct) {
        if (applyOverlayActive && api != null && !api.getToken().isEmpty()) {
            api.showSetupOverlay(label, detail, pct);
        }
        main.post(() -> sink.onStep(idx, total, label, detail, pct));
    }

    private void emitLog(TvSetupWizard.ApplySink sink, String line) {
        main.post(() -> sink.onLog(line));
    }

    @Override
    public void startMdnsScan(Consumer<List<AdbMdnsDiscovery.DiscoveredService>> onServices, Consumer<String> onStatus) {
        stopMdnsScan();
        AdbMdnsDiscovery disc = new AdbMdnsDiscovery(activity, new AdbMdnsDiscovery.Listener() {
            @Override
            public void onServicesChanged(List<AdbMdnsDiscovery.DiscoveredService> services) {
                main.post(() -> {
                    if (onServices != null) onServices.accept(services);
                });
            }

            @Override
            public void onStatus(String message) {
                main.post(() -> {
                    if (onStatus != null) onStatus.accept(message);
                });
            }
        });
        mdnsDiscovery = disc;
        disc.start();
    }

    @Override
    public void stopMdnsScan() {
        AdbMdnsDiscovery d = mdnsDiscovery;
        mdnsDiscovery = null;
        if (d != null) d.stop();
    }

    @Override
    public void pairWireless(
            String host,
            int pairingPort,
            String pairingCode,
            int connectPort,
            Consumer<String> onStatus,
            TvSetupWizard.PairCallback onDone) {
        if (!TlsKeyExporter.isWirelessPairingSupported()) {
            main.post(() -> {
                if (onDone != null) onDone.onResult(false, TlsKeyExporter.unsupportedApiMessage(), -1);
            });
            return;
        }
        worker.execute(() -> {
            try {
                if (onStatus != null) main.post(() -> onStatus.accept("Establishing TLS 1.3 pairing link…"));
                dadb.AdbKeyPair adbKp = AdbKeyStore.loadOrCreate(activity);
                java.security.KeyPair tlsKp = AdbKeyStore.loadOrCreateKeyPair(activity);
                java.security.cert.X509Certificate cert = AdbKeyStore.loadOrCreateCertificate(activity);
                AdbWirelessPairing pairing = new AdbWirelessPairing(tlsKp, cert);
                AdbTransport.PairingResult res = pairing.pair(host, pairingPort, pairingCode, adbKp);
                if (!res.ok) {
                    String err = res.error + (res.hint.isEmpty() ? "" : "\n" + res.hint);
                    main.post(() -> {
                        if (onDone != null) onDone.onResult(false, err, -1);
                    });
                    return;
                }
                String cleanHost = host.trim();
                prefs.edit().putString("adb_tls_host", cleanHost).apply();
                activeHost = cleanHost;
                if (connectPort >= 1 && connectPort <= 65535) {
                    activePort = connectPort;
                    prefs.edit().putString("host", cleanHost).putString("tv_ip", cleanHost).putInt("adb_port", connectPort).apply();
                }
                String msg = connectPort >= 1 && connectPort <= 65535
                        ? "Paired! Connecting via TLS ADB on " + cleanHost + ":" + connectPort + "…"
                        : "Paired with " + cleanHost + "! Select the TV's connect port or tap a discovered connect entry.";
                main.post(() -> {
                    if (onDone != null) onDone.onResult(true, msg, connectPort);
                });
            } catch (Exception e) {
                String msg = safeMsg(e, "Wireless pairing failed.");
                main.post(() -> {
                    if (onDone != null) onDone.onResult(false, msg, -1);
                });
            }
        });
    }

    private AdbTransport openAdb(String host, int port) {
        String tlsHost = prefs.getString("adb_tls_host", "");
        boolean useTls = port != AdbTransport.DEFAULT_PORT && host != null && host.equals(tlsHost);
        return useTls
                ? AdbTransport.createTls(activity.getApplicationContext(), host, port)
                : AdbTransport.createDefault(activity.getApplicationContext(), host, port);
    }

    private static void closeQuietly(AdbTransport adb) {
        if (adb != null) {
            try { adb.close(); } catch (Exception ignored) {}
        }
    }

    private static String safeMsg(Exception e, String fallback) {
        String m = e == null ? null : e.getMessage();
        return (m == null || m.trim().isEmpty()) ? fallback : m.trim();
    }
}
