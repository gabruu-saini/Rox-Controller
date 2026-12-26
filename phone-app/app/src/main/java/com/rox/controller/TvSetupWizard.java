package com.rox.controller;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Guided 5-step full-screen setup wizard for one-tap ADB TV provisioning,
 * zero-typing GUI personalization, mandatory plan review, live apply, and rollback.
 * Keeps the same session, form fields and progress callbacks across appearance changes.
 */
final class TvSetupWizard {
    private static final int TOTAL_STEPS = 5;
    private static final int MAX_LOG_LINES = 400;
    private static final int DEFAULT_ADB_PORT = 5555;
    private static final String DNS_ADGUARD = "dns.adguard-dns.com";
    private static final String DNS_ADGUARD_FAMILY = "family.adguard-dns.com";
    private static final String DNS_CLOUDFLARE = "one.one.one.one";

    static final class UiApp {
        final String pkg;
        final String label;
        final boolean isSystem;
        final boolean isEnabled;

        UiApp(String pkg, String label, boolean isSystem, boolean isEnabled) {
            this.pkg = pkg == null ? "" : pkg;
            this.label = (label == null || label.trim().isEmpty()) ? this.pkg : label.trim();
            this.isSystem = isSystem;
            this.isEnabled = isEnabled;
        }
    }

    static final class UiDisableItem {
        final String pkg;
        final String label;
        final String reason;
        final String risk; // "low" | "medium"
        boolean selected;
        final boolean locked; // true = protected system package

        UiDisableItem(String pkg, String label, String reason, String risk, boolean selected, boolean locked) {
            this.pkg = pkg == null ? "" : pkg;
            this.label = (label == null || label.trim().isEmpty()) ? this.pkg : label.trim();
            this.reason = reason == null ? "" : reason;
            this.risk = (risk == null || risk.trim().isEmpty()) ? "low" : risk.trim().toLowerCase(Locale.US);
            this.locked = locked;
            this.selected = !locked && selected;
        }
    }

    static final class UiPlan {
        String source = "heuristic"; // "ai:Gemini" | "heuristic"
        String summary = "";
        String greetingName = "";
        int columns = 4; // 3..6
        int dockColumns = 5; // 4..8
        List<String> dockPackages = new ArrayList<>();
        List<String> hiddenPackages = new ArrayList<>();
        boolean showRecentlyWatched = true;
        boolean useWallpaper = true;
        int wallpaperSeconds = 30; // 10..300
        float animScale = 0.5f; // 0.0f | 0.5f | 1.0f
        boolean trimCaches = true;
        boolean enableAdBlockDns = false;
        String privateDnsHost = ""; // "" or allowlisted DNS host
        boolean setDefaultHome = true;
        String quickHdmiInput = "";
        String quickHdmiName = "";
        String voiceLang = "en";
        boolean installMrowser = true;
        boolean installKodi = true;
        boolean mrowserAlreadyInstalled = false;
        boolean kodiAlreadyInstalled = false;
        int storageFreeMb = 0;
        boolean lowStorageForKodi = false;
        List<UiDisableItem> disableItems = new ArrayList<>();
        List<String> rejectedNotes = new ArrayList<>();
        Map<String, String> appLabels = new LinkedHashMap<>();
    }

    static final class PrefsInput {
        String preset = "minimal"; // "minimal" | "family" | "cinema" | "speed"
        String greetingName = "";
        String voiceLang = "en"; // "en" | "hi" | "pa" | "hinglish"
        int columns = 4; // 3..6
        boolean useWallpaper = true;
        int wallpaperSeconds = 30; // 10..300
        boolean showRecentlyWatched = true;
        boolean optimizeDebloat = true;
        boolean adBlockDns = true;
        String dnsHost = DNS_ADGUARD;
        boolean setDefaultHome = true;
        String quickHdmiInput = "";
        String quickHdmiName = "";
        String aiProvider = AiAssistant.PROV_GEMINI;
        String aiKey = "";
        String aiModel = "";
        String aiLocalUrl = "";
        boolean skipAi = false;
    }

    static final class ProvisionSummary {
        final boolean ok;
        final String tvModel;
        final String abi;
        final String androidRelease;
        final int ramMb;
        final int storageFreeMb;
        final String artifactSource; // "github" | "bundled" | "mixed"
        final boolean tvdRunning;
        final boolean healthOk;
        final List<UiApp> installedApps;
        final List<String> hdmiInputs;
        final String error;
        final String hint;

        ProvisionSummary(boolean ok, String tvModel, String abi, String androidRelease,
                         int ramMb, String artifactSource, boolean tvdRunning,
                         boolean healthOk, List<UiApp> installedApps, List<String> hdmiInputs,
                         String error, String hint) {
            this(ok, tvModel, abi, androidRelease, ramMb, 0, artifactSource, tvdRunning,
                    healthOk, installedApps, hdmiInputs, error, hint);
        }

        ProvisionSummary(boolean ok, String tvModel, String abi, String androidRelease,
                         int ramMb, int storageFreeMb, String artifactSource, boolean tvdRunning,
                         boolean healthOk, List<UiApp> installedApps, List<String> hdmiInputs,
                         String error, String hint) {
            this.ok = ok;
            this.tvModel = tvModel == null ? "" : tvModel;
            this.abi = abi == null ? "" : abi;
            this.androidRelease = androidRelease == null ? "" : androidRelease;
            this.ramMb = ramMb;
            this.storageFreeMb = storageFreeMb;
            this.artifactSource = artifactSource == null ? "" : artifactSource;
            this.tvdRunning = tvdRunning;
            this.healthOk = healthOk;
            List<UiApp> appsCopy = new ArrayList<>();
            if (installedApps != null) {
                for (UiApp app : installedApps) {
                    if (app != null && !app.pkg.isEmpty()) appsCopy.add(app);
                }
            }
            this.installedApps = appsCopy;
            List<String> hdmiCopy = new ArrayList<>();
            if (hdmiInputs != null) {
                for (String h : hdmiInputs) {
                    if (h != null && !h.trim().isEmpty()) hdmiCopy.add(h.trim());
                }
            }
            this.hdmiInputs = hdmiCopy;
            this.error = error == null ? "" : error;
            this.hint = hint == null ? "" : hint;
        }
    }

    interface ProgressSink {
        void onStep(int index, int total, String label, String detail, int percent);
        void onLog(String line);
        void onComplete(ProvisionSummary summary);
    }

    interface PlanSink {
        void onStatus(String message);
        void onReady(UiPlan plan);
        void onError(String message);
    }

    interface ApplySink {
        void onStep(int index, int total, String label, String detail, int percent);
        void onLog(String line);
        void onDone(boolean ok, String summary, String hint);
    }

    interface PairCallback {
        void onResult(boolean ok, String message, int connectPort);
    }

    interface Host {
        String initialHost();
        boolean hasExistingRollback();
        AiAssistant.Config loadAiConfig(String providerId);
        default String savedAiProvider() {
            return AiAssistant.PROV_GEMINI;
        }
        void saveAiConfig(String providerId, String key, String model, String localUrl);
        void onShowOllamaMeme(Runnable onAccepted);
        void findTv(Consumer<String> onFound, Consumer<String> onError);
        void startProvision(String tvIp, int port, ProgressSink sink);
        void cancelProvision();
        void generatePlan(PrefsInput prefs, PlanSink sink);
        void applyPlan(UiPlan approvedPlan, ApplySink sink);
        void undoLastChanges(ApplySink sink);
        void exportProfile(UiPlan plan, Consumer<String> onResult);
        void requestMicPermission();
        boolean hasMicPermission();
        void onWizardFinished(String tvIp, boolean launchSimpleMode);
        default void onWizardClosed() {}
        default void probeRemoteHttp(String tvIp, Consumer<Boolean> onResult) {
            if (onResult != null) onResult.accept(false);
        }
        default void connectDirectToRemote(String tvIp, Consumer<String> onLog, Consumer<Boolean> onDone) {
            if (onDone != null) onDone.accept(false);
        }
        default void scanQrToPair(Consumer<Boolean> onDone) {
            if (onDone != null) onDone.accept(false);
        }
        default void openBloatScanner(String tvIp, int adbPort, Runnable onApplied) {}
        default void startMdnsScan(Consumer<List<AdbMdnsDiscovery.DiscoveredService>> onServices, Consumer<String> onStatus) {}
        default void stopMdnsScan() {}
        default void pairWireless(
                String host,
                int pairingPort,
                String pairingCode,
                int connectPort,
                Consumer<String> onStatus,
                PairCallback onDone) {
            if (onDone != null) onDone.onResult(false, TlsKeyExporter.unsupportedApiMessage(), -1);
        }
    }

    static void show(MainActivity activity, UiKit.Colors colors, Host host) {
        if (activity == null || host == null) return;
        try {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            UiKit.Colors c = colors != null ? colors : new UiKit.Colors(activity);
            new WizardSession(activity, c, host).open();
        } catch (Exception ignored) {
        }
    }

    private TvSetupWizard() {}

    // ------------------------------------------------------------ Wizard Session Controller

    private static final class WizardSession {
        private static final String[] PROVISION_DEFAULT_LABELS = {
                "Connecting ADB",
                "Detecting ABI",
                "Fetching Artifacts",
                "Deploying tvd",
                "Installing Launcher",
                "Verifying & Pairing"
        };
        private static final String[] PROVISION_DEFAULT_DETAILS = {
                "Opening Wi-Fi debugging link",
                "Checking CPU, Android version & RAM",
                "Getting latest APK & helper binary",
                "Starting lightweight TV daemon",
                "Setting up Rox Home launcher",
                "Checking health & discovering apps"
        };
        private static final String[] APPLY_DEFAULT_LABELS = {
                "Saving rollback snapshot",
                "Updating TV launcher layout",
                "Applying safe optimizations",
                "Setting up optional TV apps",
                "Setting default Home launcher",
                "Syncing remote shortcuts",
                "All set!"
        };
        private static final String[] APPLY_DEFAULT_DETAILS = {
                "Backing up current TV settings",
                "Pushing columns, wallpaper & greeting",
                "Tuning speed, DNS & reversible apps",
                "Installing mrowser & Kodi if selected",
                "Switching TV Home button to Rox Launcher",
                "Updating Quick HDMI toggle & preferences",
                "Rollback saved for one-tap Undo"
        };

        private final MainActivity activity;
        private UiKit.Colors colors;
        private LinearLayout root;
        private FrameLayout appearanceControls;
        private ThemePreviewView themePreview;
        private final Host host;
        private final Handler ui = new Handler(Looper.getMainLooper());
        private final Dialog dialog;

        private boolean dismissed;
        private int currentStep;
        private int provisionToken;
        private int planToken;
        private int applyToken;
        private boolean provisioning;
        private boolean generatingPlan;
        private boolean applying;
        private boolean isUndoRun;
        private boolean applySucceeded;
        private boolean findingTv;
        private boolean launchSimpleMode;
        private boolean hiddenExpanded;
        private boolean rejectedExpanded;
        private boolean compatShowAllSystem;

        private String activeHost = "";
        private int activePort = DEFAULT_ADB_PORT;
        private ProvisionSummary lastSummary;
        private final PrefsInput prefs = new PrefsInput();
        private UiPlan currentPlan;

        // Shared Chrome
        private StepDotsView stepDots;
        private TextView stepCounterTv;
        private TextView headerUndoBtn;
        private FrameLayout stepStage;
        private final View[] stepViews = new View[TOTAL_STEPS];
        private LinearLayout bottomBar;

        // Step 0 Views
        private EditText ipInput;
        private EditText portInput;
        private TextView findTvBtn;
        private TextView step0StatusTv;
        private TextView android11Toggle;
        private LinearLayout android11Body;
        private boolean android11Expanded;
        private LinearLayout mdnsListContainer;
        private TextView mdnsStatusTv;
        private EditText pairEndpointInput;
        private EditText pairCodeInput;
        private EditText connectPortInput;
        private TextView pairStatusTv;
        private TextView pairSubmitBtn;
        private int lastDiscoveredConnectPort = -1;
        private String lastDiscoveredConnectHost = "";

        // Step 1 Views
        private TextView provBannerTitle;
        private TextView provBannerSub;
        private TextView provPercentTv;
        private StepDotPulseView provPulseDot;
        private AnimatedProgressBar provProgressBar;
        private LinearLayout provStepsCard;
        private final List<StepRowHolder> provRows = new ArrayList<>();
        private ChipFlowLayout provHwChips;
        private LinearLayout provErrorCard;
        private TextView provErrorTitle;
        private TextView provErrorMsg;
        private TextView provErrorHint;
        private LogDrawerHolder provLogDrawer;
        private TextView provNextBtn;
        private TextView provRetryBtn;
        private TextView provCancelBtn;
        private LinearLayout provDirectCard;
        private TextView provDirectBtn;
        private boolean remoteHttpReachable;
        private boolean connectingDirect;
        private int remoteProbeToken;
        private String probedHost = "";

        // Step 2 Views
        private final Map<String, View> presetCards = new LinkedHashMap<>();
        private final Map<String, TextView> presetTitles = new LinkedHashMap<>();
        private final Map<String, TextView> presetSubs = new LinkedHashMap<>();
        private EditText greetingInput;
        private final Map<String, TextView> langChips = new LinkedHashMap<>();
        private TextView micPermBtn;
        private SlidingSegView colSeg;
        private Switch wallpaperSwitch;
        private TextView wallpaperSecVal;
        private SeekBar wallpaperSeek;
        private Switch recentsSwitch;
        private ChipFlowLayout hdmiChips;
        private EditText hdmiLabelInput;
        private Switch defaultHomeSwitch;
        private Switch debloatSwitch;
        private Switch dnsSwitch;
        private ChipFlowLayout dnsChips;
        private final Map<String, TextView> dnsChipViews = new LinkedHashMap<>();
        private ChipFlowLayout providerChips;
        private final Map<String, TextView> providerChipViews = new LinkedHashMap<>();
        private LinearLayout aiFieldsBox;
        private EditText aiKeyInput;
        private TextView aiKeyToggleBtn;
        private boolean aiKeyVisible;
        private EditText aiModelInput;
        private TextView aiLocalUrlLabel;
        private EditText aiLocalUrlInput;
        private LinearLayout aiInlineErrorBox;
        private TextView aiInlineErrorTv;
        private FrameLayout thinkingOverlay;
        private TextView thinkingStatusTv;
        private TextView thinkingSubTv;
        private ProgressRingView thinkingRing;
        private TextView generateBtn;

        // Step 3 Views
        private LinearLayout reviewContent;
        private TextView reviewToastTv;

        // Step 4 Views
        private StepDotPulseView applyPulseDot;
        private TextView applyBannerTitle;
        private TextView applyBannerSub;
        private TextView applyPercentTv;
        private AnimatedProgressBar applyProgressBar;
        private LinearLayout applyStepsCard;
        private final List<StepRowHolder> applyRows = new ArrayList<>();
        private LinearLayout applyResultCard;
        private TextView applyResultBadge;
        private TextView applyResultTitle;
        private TextView applyResultMsg;
        private TextView applyResultHint;
        private ChipFlowLayout applyResultChips;
        private LinearLayout applyActionsCard;
        private TextView applyUndoBtn;
        private TextView applyExportBtn;
        private TextView applyToastTv;
        private SlidingSegView launchModeSeg;
        private LogDrawerHolder applyLogDrawer;
        private TextView applyBackBtn;
        private TextView applyRetryBtn;
        private TextView applyFinishBtn;

        WizardSession(MainActivity activity, UiKit.Colors colors, Host host) {
            this.activity = activity;
            this.colors = colors;
            this.host = host;

            this.dialog = new Dialog(activity, RoxTheme.fullscreenTheme(activity)) {
                @Override
                public void onBackPressed() {
                    handleBackNavigation();
                }

                @Override
                public void onWindowFocusChanged(boolean hasFocus) {
                    super.onWindowFocusChanged(hasFocus);
                    if (hasFocus) refreshMicButton();
                }
            };
        }

        void open() {
            try {
                String initial = safe(host.initialHost()).trim();
                parseAndStoreEndpoint(initial, DEFAULT_ADB_PORT);
            } catch (Exception ignored) {
            }

            // Initialize AI provider from saved config without resetting non-default choices
            String savedProv = safe(host.savedAiProvider()).trim();
            prefs.aiProvider = savedProv.isEmpty() ? AiAssistant.PROV_GEMINI : savedProv;
            loadProviderIntoPrefs(prefs.aiProvider);

            Window w = dialog.getWindow();
            if (w != null) {
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
                w.setBackgroundDrawable(new ColorDrawable(colors.surface));
                RoxTheme.applyBars(w, colors);
                if (Build.VERSION.SDK_INT >= 28) {
                    WindowManager.LayoutParams lp = w.getAttributes();
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    w.setAttributes(lp);
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    w.setDecorFitsSystemWindows(false);
                }
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
                w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }

            root = new LinearLayout(activity) {
                @Override protected void onConfigurationChanged(android.content.res.Configuration config) {
                    super.onConfigurationChanged(config);
                    // Finish dispatching the configuration before replacing the selector children.
                    post(() -> {
                        if (alive() && new UiKit.Colors(activity).dark != colors.dark) refreshTheme();
                    });
                }
            };
            root.setOrientation(LinearLayout.VERTICAL);
            backdrop(root, () -> RoxTheme.backdrop(colors));
            root.setFocusableInTouchMode(true);

            final int hPad = dp(16);
            root.setPadding(hPad, dp(24), hPad, dp(16));
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets bars = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                    int bottom = Math.max(bars.bottom, ime.bottom);
                    v.setPadding(
                            hPad + bars.left,
                            Math.max(dp(12), bars.top + dp(8)),
                            hPad + bars.right,
                            bottom + dp(8));
                } else {
                    int top = Math.max(dp(20), insets.getSystemWindowInsetTop() + dp(6));
                    int bottom = insets.getSystemWindowInsetBottom() + dp(8);
                    v.setPadding(hPad, top, hPad, bottom);
                }
                return insets;
            });

            root.addView(buildHeader(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            FrameLayout stageWrap = new FrameLayout(activity);
            stepStage = new FrameLayout(activity);
            stageWrap.addView(stepStage, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            thinkingOverlay = buildThinkingOverlay();
            thinkingOverlay.setVisibility(View.GONE);
            stageWrap.addView(thinkingOverlay, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            root.addView(stageWrap, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            bottomBar = new LinearLayout(activity);
            bottomBar.setOrientation(LinearLayout.HORIZONTAL);
            bottomBar.setGravity(Gravity.CENTER_VERTICAL);
            bottomBar.setPadding(0, dp(10), 0, dp(2));
            root.addView(bottomBar, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            stepViews[0] = buildStep0Connect();
            stepViews[1] = buildStep1Provision();
            stepViews[2] = buildStep2Prefs();
            stepViews[3] = buildStep3Review();
            stepViews[4] = buildStep4Apply();

            for (int i = 0; i < TOTAL_STEPS; i++) {
                stepViews[i].setVisibility(i == 0 ? View.VISIBLE : View.GONE);
                stepStage.addView(stepViews[i], new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }

            dialog.setContentView(root);
            dialog.setOnDismissListener(d -> cleanupOnDismiss());
            dialog.show();

            updateHeader(0, false);
            rebuildBottomBarForStep(0);
            UiKit.jellyEnter(stepViews[0], 40, 14f);
        }

        private void bindAppearanceControls() {
            appearanceControls.removeAllViews();
            appearanceControls.addView(AppearanceControls.create(activity, this::refreshTheme));
        }

        // Retint the existing hierarchy rather than relaunching the wizard. This preserves form
        // drafts (including masked fields), focus, logs and live provisioning/apply callbacks.
        private void refreshTheme() {
            if (!alive()) return;
            colors = new UiKit.Colors(activity);
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(colors.surface));
                RoxTheme.applyBars(window, colors);
            }
            refreshColors(root);
            themePreview.setColors(colors);
            bindAppearanceControls();
        }

        private void refreshColors(View view) {
            if (view == appearanceControls) return;
            if (view.getTag() instanceof StyleBinding style) {
                if (style.foreground != null && view instanceof TextView text) {
                    text.setTextColor(style.foreground.getAsInt());
                }
                if (style.background != null) view.setBackground(style.background.get());
            }
            if (view instanceof EditText field) field.setHintTextColor(colors.onSurfaceMuted);
            if (view instanceof Switch sw) RoxTheme.styleSwitch(sw);
            if (view instanceof SeekBar seek) styleSeekBar(seek);
            if (view instanceof SlidingSegView segments) {
                segments.setColors(colors.surfaceHighest, colors.primary, colors.onPrimary, colors.onSurfaceVariant);
            }
            if (view instanceof UiKit.IconView icon) icon.setTint(colors.onSurface);
            if (view instanceof PaletteView artwork) {
                artwork.colors = colors;
                artwork.invalidate();
            }
            if (view instanceof StepDotPulseView) view.invalidate();
            if (view instanceof ViewGroup group) {
                for (int i = 0; i < group.getChildCount(); i++) refreshColors(group.getChildAt(i));
            }
        }

        // Store semantic suppliers on each wizard-owned view; detached review rows can be
        // collected immediately, and equal-valued tones can diverge in a different palette.
        private static final class StyleBinding {
            IntSupplier foreground;
            Supplier<Drawable> background;

            static StyleBinding of(View view) {
                if (view.getTag() instanceof StyleBinding style) return style;
                StyleBinding style = new StyleBinding();
                view.setTag(style);
                return style;
            }
        }

        private static void tint(TextView text, IntSupplier role) {
            StyleBinding.of(text).foreground = role;
            text.setTextColor(role.getAsInt());
        }

        private static void backdrop(View view, Supplier<Drawable> factory) {
            StyleBinding.of(view).background = factory;
            view.setBackground(factory.get());
        }

        private void styleSeekBar(SeekBar seek) {
            seek.setProgressTintList(ColorStateList.valueOf(colors.primary));
            seek.setThumbTintList(ColorStateList.valueOf(colors.primary));
            seek.setProgressBackgroundTintList(ColorStateList.valueOf(colors.surfaceHighest));
        }

        private boolean alive() {
            return !dismissed
                    && dialog.isShowing()
                    && !activity.isFinishing()
                    && !activity.isDestroyed();
        }

        private void safeUi(Runnable r) {
            if (r == null) return;
            ui.post(() -> {
                if (!alive()) return;
                try {
                    r.run();
                } catch (Exception ignored) {
                }
            });
        }

        private void cleanupOnDismiss() {
            if (dismissed) return;
            dismissed = true;
            Window w = dialog.getWindow();
            if (w != null) {
                w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            provisionToken++;
            remoteProbeToken++;
            planToken++;
            applyToken++;
            if (provisioning) {
                provisioning = false;
                try {
                    host.cancelProvision();
                } catch (Exception ignored) {
                }
            }
            if (provPulseDot != null) provPulseDot.stop();
            if (applyPulseDot != null) applyPulseDot.stop();
            if (thinkingRing != null) thinkingRing.stop();
            if (provProgressBar != null) provProgressBar.cancel();
            if (applyProgressBar != null) applyProgressBar.cancel();
            if (stepDots != null) stepDots.cancel();
            try {
                host.stopMdnsScan();
            } catch (Exception ignored) {
            }
            try {
                host.onWizardClosed();
            } catch (Exception ignored) {
            }
        }

        private void handleBackNavigation() {
            if (generatingPlan) {
                cancelPlanGeneration();
                return;
            }
            if (provisioning || applying) {
                confirmAndClose();
                return;
            }
            if (currentStep == 3) {
                goToStep(2);
            } else if (currentStep == 2) {
                goToStep(lastSummary != null ? 1 : 0);
            } else if (currentStep == 1) {
                goToStep(0);
            } else if (currentStep == 4 && !applySucceeded) {
                goToStep(currentPlan != null ? 3 : 0);
            } else {
                confirmAndClose();
            }
        }

        private void confirmAndClose() {
            if (!alive()) return;
            if (provisioning || applying) {
                RoxTheme.alert(activity)
                        .setTitle(provisioning ? "Stop TV setup?" : "Stop applying changes?")
                        .setMessage("Closing now stops waiting for the TV. You can safely re-run setup anytime.")
                        .setPositiveButton("Close Wizard", (d, w) -> safeDismiss())
                        .setNegativeButton("Keep Running", null)
                        .show();
                return;
            }
            safeDismiss();
        }

        private void safeDismiss() {
            try {
                if (dialog.isShowing() && !activity.isFinishing() && !activity.isDestroyed()) {
                    dialog.dismiss();
                }
            } catch (Exception ignored) {
            }
        }

        private void goToStep(int target) {
            if (target < 0 || target >= TOTAL_STEPS || target == currentStep) return;
            int prev = currentStep;
            currentStep = target;

            if (target == 2) {
                refreshHdmiChips();
                refreshMicButton();
                syncPrefsWidgets();
            } else if (target == 3) {
                rebuildReviewContent();
            }

            float dir = target > prev ? 1f : -1f;
            UiKit.jellySwap(stepViews[prev], stepViews[target], dir);
            if (stepViews[target] instanceof ScrollView) {
                final ScrollView sv = (ScrollView) stepViews[target];
                sv.post(() -> sv.scrollTo(0, 0));
            }
            updateHeader(target, true);
            rebuildBottomBarForStep(target);
        }

        private void updateHeader(int step, boolean animate) {
            stepDots.setActive(step, animate);
            stepCounterTv.setText("Step " + (step + 1) + " of " + TOTAL_STEPS);
            boolean rollback = false;
            try {
                rollback = host.hasExistingRollback();
            } catch (Exception ignored) {
            }
            headerUndoBtn.setVisibility(rollback && step != 4 ? View.VISIBLE : View.GONE);
        }

        // ------------------------------------------------------------ Header

        private View buildHeader() {
            LinearLayout wrap = new LinearLayout(activity);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(0, 0, 0, dp(10));

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout left = new LinearLayout(activity);
            left.setOrientation(LinearLayout.VERTICAL);

            stepDots = new StepDotsView(activity, TOTAL_STEPS, colors);
            left.addView(stepDots, new LinearLayout.LayoutParams(dp(118), dp(14)));

            stepCounterTv = makeText("Step 1 of 5", 12.5f, () -> colors.onSurfaceVariant, true);
            stepCounterTv.setPadding(dp(2), dp(4), 0, 0);
            left.addView(stepCounterTv);

            row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            headerUndoBtn = pillButton("Undo TV", () -> colors.warningBg, () -> colors.warningFg, 12f, 13, 7);
            headerUndoBtn.setVisibility(View.GONE);
            headerUndoBtn.setOnClickListener(v -> confirmAndRunUndo());
            LinearLayout.LayoutParams undoLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            undoLp.rightMargin = dp(8);
            row.addView(headerUndoBtn, undoLp);

            FrameLayout closeBtn = new FrameLayout(activity);
            backdrop(closeBtn, () -> UiKit.shape(activity, colors.surfaceHigh, 20));
            UiKit.attachExpressivePress(closeBtn);
            closeBtn.setContentDescription("Close setup wizard");
            UiKit.IconView closeIcon = new UiKit.IconView(activity, UiKit.IconView.CLOSE, colors.onSurface);
            closeBtn.addView(closeIcon, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
            closeBtn.setOnClickListener(v -> confirmAndClose());
            row.addView(closeBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));

            wrap.addView(row);
            return wrap;
        }

        // ------------------------------------------------------------ Step 0: Connect TV

        private View buildStep0Connect() {
            ScrollView sv = makeScroll();
            LinearLayout body = makeScrollBody();

            // Hero
            LinearLayout hero = new LinearLayout(activity);
            hero.setOrientation(LinearLayout.VERTICAL);
            hero.setGravity(Gravity.CENTER_HORIZONTAL);
            hero.setPadding(0, dp(10), 0, dp(14));

            UiKit.RoxLogoView logo = new UiKit.RoxLogoView(activity);
            LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(72), dp(72));
            logoLp.bottomMargin = dp(14);
            hero.addView(logo, logoLp);

            TextView title = makeText("One-Tap TV Setup", 26f, () -> colors.onSurface, true);
            title.setGravity(Gravity.CENTER);
            hero.addView(title);

            TextView sub = makeText(
                    "Connect over Wi-Fi to install the lightweight Rox launcher and helper daemon. "
                            + "Enable Network/ADB debugging on your TV and tap Allow once when prompted.",
                    13.5f, () -> colors.onSurfaceVariant, false);
            sub.setGravity(Gravity.CENTER);
            sub.setLineSpacing(dp(2), 1.05f);
            sub.setPadding(dp(8), dp(8), dp(8), 0);
            hero.addView(sub);

            body.addView(hero);

            // Safety reassurance pill
            LinearLayout safePill = new LinearLayout(activity);
            safePill.setOrientation(LinearLayout.HORIZONTAL);
            safePill.setGravity(Gravity.CENTER_VERTICAL);
            backdrop(safePill, () -> UiKit.outlined(activity,
                    UiKit.Colors.applyAlpha(colors.primaryContainer, 0x55), 16,
                    UiKit.Colors.applyAlpha(colors.primary, 0x40), 1f));
            safePill.setPadding(dp(12), dp(9), dp(12), dp(9));
            TextView safeText = makeText(
                    "Re-running setup keeps your existing pairings & favorites safe.",
                    12.5f, () -> colors.onSurface, false);
            safePill.addView(safeText);
            LinearLayout.LayoutParams safeLp = matchWrap();
            safeLp.bottomMargin = dp(14);
            body.addView(safePill, safeLp);

            // TV Address Card
            LinearLayout addrCard = makeCard(22, () -> colors.surfaceContainer);
            TextView addrTitle = makeText("TV IP Address", 13.5f, () -> colors.onSurface, true);
            addrCard.addView(addrTitle);

            LinearLayout inputRow = new LinearLayout(activity);
            inputRow.setOrientation(LinearLayout.HORIZONTAL);
            inputRow.setGravity(Gravity.CENTER_VERTICAL);
            inputRow.setPadding(0, dp(10), 0, 0);

            ipInput = makeInput("192.168.1.50 or IP:port", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            ipInput.setText(formatEndpointForField());
            inputRow.addView(ipInput, new LinearLayout.LayoutParams(0, dp(48), 1f));

            findTvBtn = pillButton("Find TV", () -> colors.secondaryContainer, () -> colors.onSecondaryContainer, 13f, 15, 11);
            findTvBtn.setOnClickListener(v -> triggerFindTv());
            LinearLayout.LayoutParams findLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
            findLp.leftMargin = dp(8);
            inputRow.addView(findTvBtn, findLp);
            addrCard.addView(inputRow);

            step0StatusTv = makeText("", 12.5f, () -> colors.onSurfaceVariant, false);
            step0StatusTv.setVisibility(View.GONE);
            step0StatusTv.setPadding(dp(4), dp(8), dp(4), 0);
            addrCard.addView(step0StatusTv);

            body.addView(addrCard, cardMargin(12));

            // Collapsible Android 11+ / Google TV card
            LinearLayout infoCard = makeCard(20, () -> colors.surfaceContainer);
            android11Toggle = makeText("Using Android 11+ / Google TV?  ▾", 13.5f, () -> colors.primary, true);
            android11Toggle.setGravity(Gravity.CENTER_VERTICAL);
            android11Toggle.setMinimumHeight(dp(48));
            android11Toggle.setPadding(0, dp(2), 0, dp(2));
            infoCard.addView(android11Toggle);

            android11Body = new LinearLayout(activity);
            android11Body.setOrientation(LinearLayout.VERTICAL);
            android11Body.setVisibility(View.GONE);
            android11Body.setPadding(0, dp(10), 0, 0);

            TextView infoTxt = makeText(
                    "• Classic Android TV (port 5555): Enable Developer Options → USB / Network Debugging, then enter the TV IP above.\n"
                            + "• Already installed Rox Controller on your TV? Tap \"Scan TV QR\" below to connect without ADB.",
                    12.5f, () -> colors.onSurfaceVariant, false);
            infoTxt.setLineSpacing(dp(2), 1.08f);
            android11Body.addView(infoTxt);

            // Wireless Debugging (6-digit SPAKE2+ pairing) section
            LinearLayout wlHeader = new LinearLayout(activity);
            wlHeader.setOrientation(LinearLayout.HORIZONTAL);
            wlHeader.setGravity(Gravity.CENTER_VERTICAL);
            wlHeader.setPadding(0, dp(12), 0, dp(6));
            TextView wlTitle = makeText("Wireless Debugging (6-Digit Code)", 13f, () -> colors.onSurface, true);
            wlHeader.addView(wlTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            android11Body.addView(wlHeader);

            if (!TlsKeyExporter.isWirelessPairingSupported()) {
                TextView unsupportedTv = makeText(
                        TlsKeyExporter.unsupportedApiMessage(), 12f, () -> colors.warningFg, false);
                unsupportedTv.setPadding(dp(10), dp(8), dp(10), dp(8));
                backdrop(unsupportedTv, () -> UiKit.shape(activity, colors.warningBg, 12));
                android11Body.addView(unsupportedTv, matchWrap());
            } else {
                TextView scanMdnsBtn = pillButton("Scan Wi-Fi (mDNS)", () -> colors.secondaryContainer, () -> colors.onSecondaryContainer, 12f, 12, 8);
                wlHeader.addView(scanMdnsBtn);

                mdnsStatusTv = makeText("Tap Scan Wi-Fi to auto-discover pairing & connect services.", 11.5f, () -> colors.onSurfaceMuted, false);
                mdnsStatusTv.setPadding(0, 0, 0, dp(6));
                android11Body.addView(mdnsStatusTv);

                mdnsListContainer = new LinearLayout(activity);
                mdnsListContainer.setOrientation(LinearLayout.VERTICAL);
                android11Body.addView(mdnsListContainer, matchWrap());

                scanMdnsBtn.setOnClickListener(v -> triggerMdnsScan());

                TextView manualLbl = makeText("Or enter manually:", 12f, () -> colors.onSurfaceVariant, true);
                manualLbl.setPadding(0, dp(10), 0, dp(6));
                android11Body.addView(manualLbl);

                pairEndpointInput = makeInput("Pairing IP:port (e.g. 192.168.1.50:37123)",
                        InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
                android11Body.addView(pairEndpointInput, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

                LinearLayout codeRow = new LinearLayout(activity);
                codeRow.setOrientation(LinearLayout.HORIZONTAL);
                codeRow.setPadding(0, dp(8), 0, 0);
                pairCodeInput = makeInput("6-digit code", InputType.TYPE_CLASS_NUMBER);
                pairCodeInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
                cLp.rightMargin = dp(8);
                codeRow.addView(pairCodeInput, cLp);

                connectPortInput = makeInput("Connect port", InputType.TYPE_CLASS_NUMBER);
                connectPortInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
                codeRow.addView(connectPortInput, new LinearLayout.LayoutParams(0, dp(48), 1f));
                android11Body.addView(codeRow);

                pairSubmitBtn = secondaryButton("Pair & Connect");
                pairSubmitBtn.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
                pLp.topMargin = dp(8);
                pairSubmitBtn.setOnClickListener(v -> triggerWirelessPairing());
                android11Body.addView(pairSubmitBtn, pLp);

                pairStatusTv = makeText("", 12f, () -> colors.onSurfaceVariant, false);
                pairStatusTv.setVisibility(View.GONE);
                pairStatusTv.setPadding(0, dp(6), 0, 0);
                android11Body.addView(pairStatusTv);
            }

            LinearLayout portRow = new LinearLayout(activity);
            portRow.setOrientation(LinearLayout.HORIZONTAL);
            portRow.setGravity(Gravity.CENTER_VERTICAL);
            portRow.setPadding(0, dp(10), 0, 0);
            TextView portLbl = makeText("Custom ADB port", 12.5f, () -> colors.onSurfaceVariant, true);
            portRow.addView(portLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            portInput = makeInput(String.valueOf(DEFAULT_ADB_PORT), InputType.TYPE_CLASS_NUMBER);
            portInput.setText(String.valueOf(activePort));
            portInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
            portRow.addView(portInput, new LinearLayout.LayoutParams(dp(96), dp(48)));
            android11Body.addView(portRow);

            infoCard.addView(android11Body);
            android11Toggle.setOnClickListener(v -> {
                android11Expanded = !android11Expanded;
                android11Toggle.setText(android11Expanded
                        ? "Using Android 11+ / Google TV?  ▴"
                        : "Using Android 11+ / Google TV?  ▾");
                if (android11Expanded) {
                    android11Body.setVisibility(View.VISIBLE);
                    UiKit.jellyEnter(android11Body, 0, 6f);
                    if (TlsKeyExporter.isWirelessPairingSupported()) {
                        triggerMdnsScan();
                    }
                } else {
                    android11Body.setVisibility(View.GONE);
                    host.stopMdnsScan();
                }
            });
            body.addView(infoCard, cardMargin(14));

            // Scan TV QR action for instant zero-ADB pairing
            TextView scanQrStep0 = secondaryButton("Scan TV QR");
            scanQrStep0.setGravity(Gravity.CENTER);
            scanQrStep0.setOnClickListener(v -> triggerQrScanFromWizard());
            LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
            qrLp.topMargin = dp(12);
            body.addView(scanQrStep0, qrLp);

            // Skip ADB subtle text action
            TextView skipBtn = makeText("Skip ADB & Configure Remote", 13.5f, () -> colors.onSurfaceVariant, true);
            skipBtn.setMinimumHeight(dp(48));
            skipBtn.setGravity(Gravity.CENTER);
            skipBtn.setPadding(dp(16), dp(12), dp(16), dp(12));
            UiKit.attachExpressivePress(skipBtn);
            skipBtn.setOnClickListener(v -> {
                String raw = ipInput.getText() != null ? ipInput.getText().toString().trim() : "";
                parseAndStoreEndpoint(raw, readPortField());
                String hostOnly = activeHost;
                safeDismiss();
                try {
                    host.onWizardFinished(hostOnly, false);
                } catch (Exception ignored) {
                }
            });
            body.addView(skipBtn, matchWrap());

            sv.addView(body);
            return sv;
        }

        private void triggerFindTv() {
            if (findingTv) return;
            findingTv = true;
            findTvBtn.setEnabled(false);
            findTvBtn.setAlpha(0.65f);
            findTvBtn.setText("Searching…");
            showStep0Status("Scanning Wi-Fi for your TV…", () -> colors.onSurfaceVariant);
            try {
                host.findTv(
                        found -> safeUi(() -> {
                            findingTv = false;
                            findTvBtn.setEnabled(true);
                            findTvBtn.setAlpha(1f);
                            findTvBtn.setText("Find TV");
                            String clean = safe(found).trim();
                            if (!clean.isEmpty()) {
                                parseAndStoreEndpoint(clean, DEFAULT_ADB_PORT);
                                ipInput.setText(formatEndpointForField());
                                if (portInput != null) portInput.setText(String.valueOf(activePort));
                                UiKit.jellyPop(ipInput, 0.98f, 0.95f, 240);
                                showStep0Status("Found TV at " + clean, () -> colors.green);
                                probeRemoteForActiveHost();
                            } else {
                                showStep0Status("No TV found automatically. Type the TV IP above.", () -> colors.warningFg);
                            }
                        }),
                        err -> safeUi(() -> {
                            findingTv = false;
                            findTvBtn.setEnabled(true);
                            findTvBtn.setAlpha(1f);
                            findTvBtn.setText("Find TV");
                            String msg = safe(err).trim();
                            showStep0Status(msg.isEmpty()
                                    ? "Couldn't find a TV automatically. Check both devices share Wi-Fi or type its IP."
                                    : msg, () -> colors.warningFg);
                        })
                );
            } catch (Exception e) {
                findingTv = false;
                findTvBtn.setEnabled(true);
                findTvBtn.setAlpha(1f);
                findTvBtn.setText("Find TV");
                showStep0Status("Scan unavailable. Enter your TV IP address above.", () -> colors.warningFg);
            }
        }

        private void showStep0Status(String msg, IntSupplier color) {
            step0StatusTv.setText(msg);
            tint(step0StatusTv, color);
            step0StatusTv.setVisibility(View.VISIBLE);
        }

        private void triggerMdnsScan() {
            if (mdnsStatusTv == null || mdnsListContainer == null) return;
            mdnsStatusTv.setText("Scanning Wi-Fi for Wireless Debugging TVs…");
            host.startMdnsScan(
                    services -> safeUi(() -> renderMdnsServices(services)),
                    msg -> safeUi(() -> {
                        if (mdnsStatusTv != null && msg != null && !msg.isEmpty()) {
                            mdnsStatusTv.setText(msg);
                        }
                    }));
        }

        private void renderMdnsServices(List<AdbMdnsDiscovery.DiscoveredService> services) {
            if (mdnsListContainer == null) return;
            mdnsListContainer.removeAllViews();
            if (services == null || services.isEmpty()) {
                if (mdnsStatusTv != null) mdnsStatusTv.setText("No Wireless Debugging TVs found yet. Enter IP:port manually below.");
                return;
            }
            if (mdnsStatusTv != null) {
                mdnsStatusTv.setText("Tap a discovered TV service to fill its address:");
            }
            for (AdbMdnsDiscovery.DiscoveredService svc : services) {
                if (svc.isConnect()) {
                    lastDiscoveredConnectHost = svc.host;
                    lastDiscoveredConnectPort = svc.port;
                    if (connectPortInput != null && (connectPortInput.getText() == null
                            || connectPortInput.getText().toString().trim().isEmpty())) {
                        connectPortInput.setText(String.valueOf(svc.port));
                    }
                }
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(10), dp(8), dp(10), dp(8));
                backdrop(row, () -> UiKit.ripple(activity, colors.surfaceHigh, 12, colors.ripple));

                TextView lbl = makeText(
                        (svc.isPairing() ? "PAIR · " : "CONNECT · ") + svc.endpoint(),
                        12.5f, () -> svc.isPairing() ? colors.primary : colors.green, true);
                row.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.setOnClickListener(v -> {
                    if (svc.isPairing()) {
                        if (pairEndpointInput != null) pairEndpointInput.setText(svc.endpoint());
                        if (ipInput != null) ipInput.setText(svc.host);
                    } else {
                        activeHost = svc.host;
                        activePort = svc.port;
                        if (ipInput != null) ipInput.setText(svc.endpoint());
                        if (portInput != null) portInput.setText(String.valueOf(svc.port));
                        if (connectPortInput != null) connectPortInput.setText(String.valueOf(svc.port));
                    }
                });
                LinearLayout.LayoutParams lp = matchWrap();
                lp.bottomMargin = dp(6);
                mdnsListContainer.addView(row, lp);
            }
        }

        private void triggerWirelessPairing() {
            if (pairEndpointInput == null || pairCodeInput == null || pairStatusTv == null) return;
            String epRaw = pairEndpointInput.getText() == null ? "" : pairEndpointInput.getText().toString().trim();
            AdbTransport.Endpoint ep = AdbMdnsDiscovery.parseHostAndPortStrict(epRaw);
            if (ep == null) {
                pairStatusTv.setText("Enter pairing IP:port (e.g. 192.168.1.50:37123).");
                tint(pairStatusTv, () -> colors.error);
                pairStatusTv.setVisibility(View.VISIBLE);
                return;
            }
            String code = pairCodeInput.getText() == null ? "" : pairCodeInput.getText().toString().trim();
            if (code.length() != 6) {
                pairStatusTv.setText("Enter the 6-digit pairing code shown on your TV.");
                tint(pairStatusTv, () -> colors.error);
                pairStatusTv.setVisibility(View.VISIBLE);
                return;
            }
            int connectPort = -1;
            if (connectPortInput != null && connectPortInput.getText() != null) {
                String cpStr = connectPortInput.getText().toString().trim();
                if (!cpStr.isEmpty()) {
                    try {
                        int p = Integer.parseInt(cpStr);
                        if (p >= 1 && p <= 65535) connectPort = p;
                    } catch (NumberFormatException ignored) {}
                }
            }
            if (connectPort < 1 && ep.host.equals(lastDiscoveredConnectHost) && lastDiscoveredConnectPort > 0) {
                connectPort = lastDiscoveredConnectPort;
            }

            pairSubmitBtn.setEnabled(false);
            pairSubmitBtn.setAlpha(0.65f);
            pairStatusTv.setText("Pairing with " + ep.host + ":" + ep.port + "…");
            tint(pairStatusTv, () -> colors.onSurfaceVariant);
            pairStatusTv.setVisibility(View.VISIBLE);

            final int finalConnectPort = connectPort;
            host.pairWireless(
                    ep.host,
                    ep.port,
                    code,
                    finalConnectPort,
                    status -> safeUi(() -> {
                        if (pairStatusTv != null) pairStatusTv.setText(status);
                    }),
                    (ok, message, resolvedPort) -> safeUi(() -> {
                        if (pairSubmitBtn != null) {
                            pairSubmitBtn.setEnabled(true);
                            pairSubmitBtn.setAlpha(1f);
                        }
                        if (pairStatusTv != null) {
                            pairStatusTv.setText(message);
                            tint(pairStatusTv, () -> ok ? colors.green : colors.error);
                            pairStatusTv.setVisibility(View.VISIBLE);
                        }
                        if (ok) {
                            activeHost = ep.host;
                            if (resolvedPort >= 1 && resolvedPort <= 65535) {
                                activePort = resolvedPort;
                                if (ipInput != null) ipInput.setText(ep.host + ":" + resolvedPort);
                                if (portInput != null) portInput.setText(String.valueOf(resolvedPort));
                                host.stopMdnsScan();
                                goToStep(1);
                                beginProvision();
                            } else if (ipInput != null) {
                                ipInput.setText(ep.host);
                            }
                        }
                    }));
        }

        private void startSetupFromStep0() {
            String raw = ipInput.getText() != null ? ipInput.getText().toString().trim() : "";
            if (raw.isEmpty()) {
                showStep0Status("Enter your TV's IP address or tap Find TV first.", () -> colors.error);
                UiKit.jellyPop(ipInput, 1.03f, 0.95f, 220);
                return;
            }
            parseAndStoreEndpoint(raw, readPortField());
            if (activeHost.isEmpty() || activeHost.contains(" ")) {
                showStep0Status("That doesn't look like a valid IP or hostname (e.g. tv.local).", () -> colors.error);
                UiKit.jellyPop(ipInput, 1.03f, 0.95f, 220);
                return;
            }
            step0StatusTv.setVisibility(View.GONE);
            goToStep(1);
            beginProvision();
        }

        private int readPortField() {
            if (portInput == null || portInput.getText() == null) return DEFAULT_ADB_PORT;
            try {
                int p = Integer.parseInt(portInput.getText().toString().trim());
                return (p >= 1 && p <= 65535) ? p : DEFAULT_ADB_PORT;
            } catch (Exception e) {
                return DEFAULT_ADB_PORT;
            }
        }

        private void parseAndStoreEndpoint(String raw, int fallbackPort) {
            AdbTransport.Endpoint ep = AdbTransport.parseEndpoint(raw, fallbackPort);
            activeHost = ep.host;
            activePort = ep.port;
            if (portInput != null) {
                portInput.setText(String.valueOf(activePort));
            }
        }

        private String formatEndpointForField() {
            if (activeHost.isEmpty()) return "";
            return activePort != DEFAULT_ADB_PORT ? (activeHost + ":" + activePort) : activeHost;
        }

        // ------------------------------------------------------------ Step 1: Provisioning

        private View buildStep1Provision() {
            ScrollView sv = makeScroll();
            LinearLayout body = makeScrollBody();

            // Glowing live banner
            LinearLayout banner = new LinearLayout(activity);
            banner.setOrientation(LinearLayout.VERTICAL);
            backdrop(banner, () -> UiKit.outlined(activity,
                    colors.surfaceContainer, 22,
                    UiKit.Colors.applyAlpha(colors.primary, 0x66), 1.2f));
            banner.setPadding(dp(16), dp(14), dp(16), dp(14));

            LinearLayout bTop = new LinearLayout(activity);
            bTop.setOrientation(LinearLayout.HORIZONTAL);
            bTop.setGravity(Gravity.CENTER_VERTICAL);

            provPulseDot = new StepDotPulseView(activity, () -> colors.primary);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(14), dp(14));
            dotLp.rightMargin = dp(10);
            bTop.addView(provPulseDot, dotLp);

            provBannerTitle = makeText("Preparing setup…", 16f, () -> colors.onSurface, true);
            bTop.addView(provBannerTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            provPercentTv = makeText("0%", 14f, () -> colors.primary, true);
            bTop.addView(provPercentTv);
            banner.addView(bTop);

            provBannerSub = makeText("Target: " + formatEndpointForField(), 12.5f, () -> colors.onSurfaceVariant, false);
            provBannerSub.setPadding(dp(24), dp(3), 0, dp(10));
            banner.addView(provBannerSub);

            provProgressBar = new AnimatedProgressBar(activity, colors);
            banner.addView(provProgressBar, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));

            body.addView(banner, cardMargin(12));

            // Optional direct bypass when RoxControllerTV is already running on :8080
            provDirectCard = new LinearLayout(activity);
            provDirectCard.setOrientation(LinearLayout.HORIZONTAL);
            provDirectCard.setGravity(Gravity.CENTER_VERTICAL);
            backdrop(provDirectCard, () -> UiKit.outlined(activity,
                    colors.surfaceContainer, 18,
                    UiKit.Colors.applyAlpha(colors.green, 0x77), 1.1f));
            provDirectCard.setPadding(dp(14), dp(12), dp(12), dp(12));
            provDirectCard.setVisibility(View.GONE);

            LinearLayout directTextCol = new LinearLayout(activity);
            directTextCol.setOrientation(LinearLayout.VERTICAL);
            TextView directTitle = makeText("Rox Launcher detected", 13.5f, () -> colors.onSurface, true);
            directTextCol.addView(directTitle);
            TextView directSub = makeText("Skip ADB and pair straight to the remote.", 12f, () -> colors.onSurfaceVariant, false);
            directSub.setPadding(0, dp(2), dp(8), 0);
            directTextCol.addView(directSub);
            provDirectCard.addView(directTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            provDirectBtn = secondaryButton("Connect to Remote");
            provDirectBtn.setTextSize(12.5f);
            provDirectBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
            provDirectBtn.setOnClickListener(v -> connectDirectFromStep1());
            provDirectCard.addView(provDirectBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
            TextView directQrBtn = secondaryButton("QR");
            directQrBtn.setTextSize(12.5f);
            directQrBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
            directQrBtn.setOnClickListener(v -> triggerQrScanFromWizard());
            LinearLayout.LayoutParams dqrLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
            dqrLp.leftMargin = dp(6);
            provDirectCard.addView(directQrBtn, dqrLp);
            body.addView(provDirectCard, cardMargin(10));

            // 6 visual step rows
            provStepsCard = new LinearLayout(activity);
            provStepsCard.setOrientation(LinearLayout.VERTICAL);
            rebuildStepRows(provStepsCard, provRows, PROVISION_DEFAULT_LABELS, PROVISION_DEFAULT_DETAILS);
            body.addView(provStepsCard, cardMargin(12));

            // Detected hardware chip strip
            provHwChips = new ChipFlowLayout(activity, dp(6), dp(6));
            provHwChips.setVisibility(View.GONE);
            body.addView(provHwChips, cardMargin(12));

            // Friendly error hint card
            provErrorCard = makeCard(18, () -> colors.errorContainer);
            provErrorCard.setVisibility(View.GONE);
            provErrorTitle = makeText("Setup paused", 14.5f, () -> colors.error, true);
            provErrorCard.addView(provErrorTitle);
            provErrorMsg = makeText("", 13f, () -> colors.onSurface, false);
            provErrorMsg.setPadding(0, dp(4), 0, 0);
            provErrorCard.addView(provErrorMsg);
            provErrorHint = makeText("", 12.5f, () -> colors.warningFg, true);
            provErrorHint.setPadding(0, dp(8), 0, 0);
            provErrorCard.addView(provErrorHint);
            body.addView(provErrorCard, cardMargin(12));

            // Expandable technical log drawer
            provLogDrawer = buildLogDrawer("Show Details");
            body.addView(provLogDrawer.root, cardMargin(8));

            sv.addView(body);
            return sv;
        }

        private void beginProvision() {
            final int token = ++provisionToken;
            provisioning = true;
            connectingDirect = false;
            lastSummary = null;
            if (!activeHost.equalsIgnoreCase(probedHost)) {
                remoteHttpReachable = false;
            }
            updateDirectConnectUi();
            probeRemoteForActiveHost();

            provErrorCard.setVisibility(View.GONE);
            provHwChips.setVisibility(View.GONE);
            provHwChips.removeAllViews();
            provLogDrawer.clear();

            rebuildStepRows(provStepsCard, provRows, PROVISION_DEFAULT_LABELS, PROVISION_DEFAULT_DETAILS);
            markStepActive(provRows, 0, PROVISION_DEFAULT_LABELS[0], "Connecting to " + activeHost + ":" + activePort);
            provBannerTitle.setText("Connecting ADB…");
            provBannerSub.setText("Watch your TV screen and tap Allow if prompted");
            tint(provBannerTitle, () -> colors.onSurface);
            provPulseDot.setColor(() -> colors.primary);
            provPulseDot.start();
            provPercentTv.setText("2%");
            tint(provPercentTv, () -> colors.primary);
            provProgressBar.setIndeterminate(true);
            provProgressBar.setCompleteState(false, false);
            provProgressBar.setProgress(2, true);
            rebuildBottomBarForStep(1);

            final ProgressSink sink = new ProgressSink() {
                @Override
                public void onStep(int index, int total, String label, String detail, int percent) {
                    safeUi(() -> {
                        if (token != provisionToken) return;
                        int pct = Math.max(0, Math.min(100, percent));
                        ensureRowCount(provStepsCard, provRows, Math.max(total, index + 1),
                                PROVISION_DEFAULT_LABELS, PROVISION_DEFAULT_DETAILS);
                        markStepActive(provRows, index, label, detail);
                        provBannerTitle.setText(nonEmpty(label, "Working…"));
                        provBannerSub.setText(nonEmpty(detail, "Setting up your TV over Wi-Fi"));
                        provPercentTv.setText(pct + "%");
                        provProgressBar.setIndeterminate(pct < 100);
                        provProgressBar.setProgress(pct, true);
                    });
                }

                @Override
                public void onLog(String line) {
                    safeUi(() -> {
                        if (token != provisionToken) return;
                        provLogDrawer.append(line);
                    });
                }

                @Override
                public void onComplete(ProvisionSummary summary) {
                    safeUi(() -> {
                        if (token != provisionToken) return;
                        provisioning = false;
                        provPulseDot.stop();
                        provProgressBar.setIndeterminate(false);
                        lastSummary = summary;
                        if (summary != null && summary.ok) {
                            markAllDone(provRows);
                            provProgressBar.setCompleteState(true, false);
                            provProgressBar.setProgress(100, true);
                            provPercentTv.setText("100%");
                            tint(provPercentTv, () -> colors.green);
                            provPulseDot.setColor(() -> colors.green);
                            provBannerTitle.setText("TV Ready for Personalization");
                            provBannerSub.setText("All components verified and paired smoothly.");
                            populateHwChips(provHwChips, summary);
                            provHwChips.setVisibility(provHwChips.getChildCount() > 0 ? View.VISIBLE : View.GONE);
                            if (provHwChips.getVisibility() == View.VISIBLE) {
                                UiKit.jellyEnter(provHwChips, 60, 8f);
                            }
                            updateHeader(currentStep, true);
                        } else {
                            markActiveAsError(provRows);
                            provProgressBar.setCompleteState(false, true);
                            tint(provPercentTv, () -> colors.error);
                            provPulseDot.setColor(() -> colors.error);
                            provBannerTitle.setText("Setup needs a quick check");
                            String err = summary != null && !summary.error.isEmpty()
                                    ? summary.error : "Could not finish provisioning on the TV.";
                            String hint = summary != null && !summary.hint.isEmpty()
                                    ? summary.hint : "Check the TV screen and tap Allow USB debugging, then retry.";
                            provBannerSub.setText("Nothing harmful was changed.");
                            provErrorTitle.setText("Setup paused");
                            provErrorMsg.setText(err);
                            provErrorHint.setText("Tip: " + hint);
                            provErrorCard.setVisibility(View.VISIBLE);
                            UiKit.jellyEnter(provErrorCard, 0, 8f);
                            if (summary != null) {
                                populateHwChips(provHwChips, summary);
                                provHwChips.setVisibility(provHwChips.getChildCount() > 0 ? View.VISIBLE : View.GONE);
                            }
                        }
                        rebuildBottomBarForStep(1);
                        updateDirectConnectUi();
                        if (summary != null && summary.ok && provNextBtn != null) {
                            UiKit.jellyPop(provNextBtn, 0.94f, 0.92f, 360);
                        }
                    });
                }
            };

            try {
                host.startProvision(activeHost, activePort, sink);
            } catch (Exception e) {
                sink.onComplete(new ProvisionSummary(false, "", "", "", 0, "", false, false,
                        null, null, safe(e.getMessage()),
                        "Verify the TV IP address and make sure ADB debugging is enabled."));
            }
        }

        private void cancelRunningProvision() {
            provisionToken++;
            provisioning = false;
            try {
                host.cancelProvision();
            } catch (Exception ignored) {
            }
            provPulseDot.stop();
            provProgressBar.setIndeterminate(false);
            provPulseDot.setColor(() -> colors.warningFg);
            provBannerTitle.setText("Setup cancelled");
            provBannerSub.setText("Tap Retry Setup whenever you're ready.");
            markActiveAsError(provRows);
            rebuildBottomBarForStep(1);
            updateDirectConnectUi();
        }

        private void probeRemoteForActiveHost() {
            final String targetHost = safe(activeHost).trim();
            if (targetHost.isEmpty()) return;
            probedHost = targetHost;
            final int probeTok = ++remoteProbeToken;
            try {
                host.probeRemoteHttp(targetHost, reachable -> safeUi(() -> {
                    if (probeTok != remoteProbeToken) return;
                    if (!targetHost.equalsIgnoreCase(activeHost)) return;
                    remoteHttpReachable = Boolean.TRUE.equals(reachable);
                    updateDirectConnectUi();
                }));
            } catch (Exception ignored) {
            }
        }

        private void updateDirectConnectUi() {
            if (provDirectCard == null || provDirectBtn == null) return;
            boolean alreadyProvisionedOk = lastSummary != null && lastSummary.ok;
            boolean show = (remoteHttpReachable || connectingDirect) && !alreadyProvisionedOk;
            boolean wasHidden = provDirectCard.getVisibility() != View.VISIBLE;
            provDirectCard.setVisibility(show ? View.VISIBLE : View.GONE);
            provDirectBtn.setEnabled(!connectingDirect);
            provDirectBtn.setAlpha(connectingDirect ? 0.6f : 1f);
            provDirectBtn.setText(connectingDirect ? "Connecting…" : "Connect to Remote");
            if (show && wasHidden) {
                UiKit.jellyEnter(provDirectCard, 0, 8f);
            }
        }

        private void triggerQrScanFromWizard() {
            provisionToken++;
            provisioning = false;
            try {
                host.cancelProvision();
            } catch (Exception ignored) {
            }
            try {
                host.scanQrToPair(paired -> safeUi(() -> {
                    if (Boolean.TRUE.equals(paired)) {
                        safeDismiss();
                    }
                }));
            } catch (Exception ignored) {
            }
        }

        private void connectDirectFromStep1() {
            if (connectingDirect || activeHost.isEmpty()) return;
            connectingDirect = true;
            provisionToken++;
            provisioning = false;
            try {
                host.cancelProvision();
            } catch (Exception ignored) {
            }
            provErrorCard.setVisibility(View.GONE);
            provPulseDot.setColor(() -> colors.primary);
            provPulseDot.start();
            provProgressBar.setIndeterminate(true);
            provBannerTitle.setText("Pairing directly over Wi-Fi…");
            provBannerSub.setText("Watch your TV and tap Allow with your remote.");
            provLogDrawer.append("Skipping ADB — connecting directly to " + activeHost + ":8080…");
            updateDirectConnectUi();
            rebuildBottomBarForStep(1);
            try {
                host.connectDirectToRemote(
                        activeHost,
                        log -> safeUi(() -> provLogDrawer.append(log)),
                        ok -> safeUi(() -> {
                            if (Boolean.TRUE.equals(ok)) {
                                provPulseDot.stop();
                                provProgressBar.setIndeterminate(false);
                                String hostOnly = activeHost;
                                safeDismiss();
                                try {
                                    host.onWizardFinished(hostOnly, false);
                                } catch (Exception ignored) {
                                }
                            } else {
                                connectingDirect = false;
                                provPulseDot.stop();
                                provProgressBar.setIndeterminate(false);
                                provPulseDot.setColor(() -> colors.warningFg);
                                provBannerTitle.setText("Direct pairing didn't finish");
                                provBannerSub.setText("Tap Allow on your TV and retry Connect to Remote.");
                                updateDirectConnectUi();
                                rebuildBottomBarForStep(1);
                            }
                        }));
            } catch (Exception e) {
                connectingDirect = false;
                provPulseDot.stop();
                provProgressBar.setIndeterminate(false);
                updateDirectConnectUi();
                rebuildBottomBarForStep(1);
            }
        }

        private void populateHwChips(ChipFlowLayout flow, ProvisionSummary s) {
            flow.removeAllViews();
            if (!s.tvModel.isEmpty()) flow.addView(infoChip(s.tvModel, () -> colors.surfaceHigh, () -> colors.onSurface));
            if (!s.abi.isEmpty()) flow.addView(infoChip(s.abi, () -> colors.surfaceHigh, () -> colors.onSurface));
            if (!s.androidRelease.isEmpty()) flow.addView(infoChip("Android " + s.androidRelease, () -> colors.surfaceHigh, () -> colors.onSurface));
            if (s.ramMb > 0) {
                String ram = s.ramMb >= 950 && s.ramMb <= 1150 ? "1 GB RAM" : (s.ramMb + " MB RAM");
                flow.addView(infoChip(ram, () -> colors.surfaceHigh, () -> colors.onSurface));
            }
            if (!s.artifactSource.isEmpty()) {
                String src = "github".equalsIgnoreCase(s.artifactSource) ? "GitHub"
                        : "bundled".equalsIgnoreCase(s.artifactSource) ? "Offline Bundled"
                        : "Mixed";
                flow.addView(infoChip(src, () -> colors.primaryContainer, () -> colors.onPrimaryContainer));
            }
            if (s.tvdRunning) flow.addView(infoChip("tvd Running", () -> UiKit.Colors.applyAlpha(colors.green, 0x2A), () -> colors.green));
            if (s.healthOk) flow.addView(infoChip("Health OK", () -> UiKit.Colors.applyAlpha(colors.green, 0x2A), () -> colors.green));
        }

        // ------------------------------------------------------------ Step 2: Personalize Preferences

        private View buildStep2Prefs() {
            ScrollView sv = makeScroll();
            LinearLayout body = makeScrollBody();

            body.addView(makeText("Personalize Your TV", 22f, () -> colors.onSurface, true));
            TextView intro = makeText("Choose your phone’s appearance and a TV preset.", 13f, () -> colors.onSurfaceVariant, false);
            intro.setPadding(0, dp(3), 0, dp(12));
            body.addView(intro);

            LinearLayout appearance = makeCard(22, () -> colors.surfaceContainer);
            themePreview = new ThemePreviewView(activity, colors);
            appearance.addView(themePreview, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(144)));
            appearanceControls = new FrameLayout(activity);
            bindAppearanceControls();
            appearance.addView(appearanceControls, matchWrap());
            body.addView(appearance, cardMargin(14));

            // Style Presets 2x2 Grid
            body.addView(sectionLabel("TV Style Preset"));
            String[][] presets = {
                    {"minimal", "Minimal", "Clean dock, calm wall"},
                    {"family", "Family", "Big icons, safe DNS"},
                    {"cinema", "Cinema", "Dark 5-col grid"},
                    {"speed", "Speed (1 GB RAM)", "Fastest, light UI"}
            };
            LinearLayout rowA = new LinearLayout(activity);
            rowA.setOrientation(LinearLayout.HORIZONTAL);
            rowA.addView(buildPresetCard(presets[0]), weightLp(0, 5));
            rowA.addView(buildPresetCard(presets[1]), weightLp(5, 0));
            body.addView(rowA, cardMargin(8));

            LinearLayout rowB = new LinearLayout(activity);
            rowB.setOrientation(LinearLayout.HORIZONTAL);
            rowB.addView(buildPresetCard(presets[2]), weightLp(0, 5));
            rowB.addView(buildPresetCard(presets[3]), weightLp(5, 0));
            body.addView(rowB, cardMargin(14));

            // Greeting Name Card
            LinearLayout greetCard = makeCard(20, () -> colors.surfaceContainer);
            greetCard.addView(makeText("Greeting Name", 13.5f, () -> colors.onSurface, true));
            greetingInput = makeInput("e.g., Ashween", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
            greetingInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24)});
            LinearLayout.LayoutParams gLp = matchWrap();
            gLp.height = dp(48);
            gLp.topMargin = dp(8);
            greetCard.addView(greetingInput, gLp);
            body.addView(greetCard, cardMargin(12));

            // Voice Language Card
            LinearLayout langCard = makeCard(20, () -> colors.surfaceContainer);
            LinearLayout langHead = new LinearLayout(activity);
            langHead.setOrientation(LinearLayout.HORIZONTAL);
            langHead.setGravity(Gravity.CENTER_VERTICAL);
            langHead.addView(makeText("Voice Language", 13.5f, () -> colors.onSurface, true),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            micPermBtn = pillButton("Enable Mic", () -> colors.primaryContainer, () -> colors.onPrimaryContainer, 11.5f, 12, 6);
            micPermBtn.setOnClickListener(v -> {
                try {
                    host.requestMicPermission();
                } catch (Exception ignored) {
                }
                refreshMicButton();
            });
            langHead.addView(micPermBtn);
            langCard.addView(langHead);

            ChipFlowLayout langFlow = new ChipFlowLayout(activity, dp(7), dp(7));
            String[][] langs = {
                    {"en", "English"},
                    {"hinglish", "Hinglish"},
                    {"hi", "हिंदी"},
                    {"pa", "ਪੰਜਾਬੀ"}
            };
            for (String[] l : langs) {
                TextView chip = selectableChip(l[1]);
                chip.setOnClickListener(v -> {
                    prefs.voiceLang = l[0];
                    updateChipGroup(langChips, prefs.voiceLang);
                    UiKit.jellyPop(v, 0.94f, 0.92f, 240);
                });
                langChips.put(l[0], chip);
                langFlow.addView(chip);
            }
            LinearLayout.LayoutParams lfLp = matchWrap();
            lfLp.topMargin = dp(10);
            langCard.addView(langFlow, lfLp);
            body.addView(langCard, cardMargin(12));

            // Launcher Look Card
            LinearLayout lookCard = makeCard(20, () -> colors.surfaceContainer);
            lookCard.addView(makeText("Launcher Look", 13.5f, () -> colors.onSurface, true));

            TextView colLbl = makeText("Grid Columns", 12.5f, () -> colors.onSurfaceVariant, true);
            colLbl.setPadding(0, dp(10), 0, dp(6));
            lookCard.addView(colLbl);

            colSeg = new SlidingSegView(activity,
                    new String[]{"4", "5", "6"},
                    colors.surfaceHighest, colors.primary,
                    colors.onPrimary, colors.onSurfaceVariant,
                    13.5f, 4f,
                    idx -> prefs.columns = 4 + idx);
            lookCard.addView(colSeg, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

            wallpaperSwitch = makeSwitchRow(lookCard, "Wallpapers", "Rotate background photos on TV Home",
                    prefs.useWallpaper, (checked) -> {
                        prefs.useWallpaper = checked;
                        updateWallpaperControlsState();
                    });

            LinearLayout timerHead = new LinearLayout(activity);
            timerHead.setOrientation(LinearLayout.HORIZONTAL);
            timerHead.setGravity(Gravity.CENTER_VERTICAL);
            timerHead.setPadding(0, dp(8), 0, 0);
            timerHead.addView(makeText("Wallpaper Timer", 12.5f, () -> colors.onSurfaceVariant, true),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            wallpaperSecVal = makeText(prefs.wallpaperSeconds + "s", 12.5f, () -> colors.primary, true);
            timerHead.addView(wallpaperSecVal);
            lookCard.addView(timerHead);

            wallpaperSeek = new SeekBar(activity);
            wallpaperSeek.setMinimumHeight(dp(48));
            wallpaperSeek.setMax(22); // 10s + step * 5s -> 10..120s
            styleSeekBar(wallpaperSeek);
            wallpaperSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                    int sec = 10 + progress * 5;
                    prefs.wallpaperSeconds = sec;
                    wallpaperSecVal.setText(sec + "s");
                }

                @Override public void onStartTrackingTouch(SeekBar bar) {}
                @Override public void onStopTrackingTouch(SeekBar bar) {}
            });
            lookCard.addView(wallpaperSeek, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            recentsSwitch = makeSwitchRow(lookCard, "Recently Watched", "Show resume row for recent apps",
                    prefs.showRecentlyWatched, (checked) -> prefs.showRecentlyWatched = checked);

            body.addView(lookCard, cardMargin(12));

            // Quick HDMI Toggle Card
            LinearLayout hdmiCard = makeCard(20, () -> colors.surfaceContainer);
            hdmiCard.addView(makeText("Quick HDMI Toggle", 13.5f, () -> colors.onSurface, true));
            TextView hdmiSub = makeText("Adds a 1-tap input shortcut (e.g. CCTV or console).", 12f, () -> colors.onSurfaceVariant, false);
            hdmiSub.setPadding(0, dp(2), 0, dp(8));
            hdmiCard.addView(hdmiSub);

            hdmiChips = new ChipFlowLayout(activity, dp(7), dp(7));
            hdmiCard.addView(hdmiChips);

            LinearLayout hdmiNameRow = new LinearLayout(activity);
            hdmiNameRow.setOrientation(LinearLayout.HORIZONTAL);
            hdmiNameRow.setGravity(Gravity.CENTER_VERTICAL);
            hdmiNameRow.setPadding(0, dp(10), 0, 0);
            hdmiNameRow.addView(makeText("Short label (max 5 chars)", 12.5f, () -> colors.onSurfaceVariant, true),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            hdmiLabelInput = makeInput("CCTV", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
            hdmiLabelInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
            hdmiNameRow.addView(hdmiLabelInput, new LinearLayout.LayoutParams(dp(96), dp(48)));
            hdmiCard.addView(hdmiNameRow);
            body.addView(hdmiCard, cardMargin(12));

            // Optimization & Privacy Card
            LinearLayout optCard = makeCard(20, () -> colors.surfaceContainer);
            optCard.addView(makeText("Optimization & Privacy", 13.5f, () -> colors.onSurface, true));
            defaultHomeSwitch = makeSwitchRow(optCard,
                    "Set Rox Launcher as default home",
                    "Reversibly disables competing stock launchers if needed (can be undone anytime)",
                    prefs.setDefaultHome, (checked) -> prefs.setDefaultHome = checked);

            debloatSwitch = makeSwitchRow(optCard,
                    "Safe Debloat & Speed Boost",
                    "Reversible disable only — protected apps locked",
                    prefs.optimizeDebloat, (checked) -> prefs.optimizeDebloat = checked);

            dnsSwitch = makeSwitchRow(optCard,
                    "Ad-Block Private DNS",
                    "Reduces TV ad & telemetry domains over DNS-over-TLS",
                    prefs.adBlockDns, (checked) -> {
                        prefs.adBlockDns = checked;
                        updateDnsChipsState();
                    });

            dnsChips = new ChipFlowLayout(activity, dp(7), dp(7));
            String[][] dnsOptions = {
                    {DNS_ADGUARD, "AdGuard"},
                    {DNS_ADGUARD_FAMILY, "AdGuard Family"},
                    {DNS_CLOUDFLARE, "Cloudflare"}
            };
            for (String[] d : dnsOptions) {
                TextView chip = selectableChip(d[1]);
                chip.setOnClickListener(v -> {
                    if (!prefs.adBlockDns) return;
                    prefs.dnsHost = d[0];
                    updateChipGroup(dnsChipViews, prefs.dnsHost);
                    UiKit.jellyPop(v, 0.94f, 0.92f, 220);
                });
                dnsChipViews.put(d[0], chip);
                dnsChips.addView(chip);
            }
            LinearLayout.LayoutParams dnsLp = matchWrap();
            dnsLp.topMargin = dp(8);
            optCard.addView(dnsChips, dnsLp);
            body.addView(optCard, cardMargin(12));

            // AI Provider Card
            LinearLayout aiCard = makeCard(20, () -> colors.surfaceContainer);
            aiCard.addView(makeText("AI Planner Provider", 13.5f, () -> colors.onSurface, true));
            TextView aiNote = makeText("Keys stay private on this phone — never sent to your TV.", 12f, () -> colors.onSurfaceVariant, false);
            aiNote.setPadding(0, dp(2), 0, dp(8));
            aiCard.addView(aiNote);

            providerChips = new ChipFlowLayout(activity, dp(7), dp(7));
            for (AiAssistant.ProviderMeta meta : AiAssistant.PROVIDERS) {
                String label = AiAssistant.PROV_NONE.equals(meta.id) ? "Skip AI" : meta.shortLabel;
                TextView chip = selectableChip(label);
                chip.setOnClickListener(v -> onProviderChipClicked(meta.id));
                providerChipViews.put(meta.id, chip);
                providerChips.addView(chip);
            }
            aiCard.addView(providerChips);

            aiFieldsBox = new LinearLayout(activity);
            aiFieldsBox.setOrientation(LinearLayout.VERTICAL);
            aiFieldsBox.setPadding(0, dp(10), 0, 0);

            LinearLayout keyRow = new LinearLayout(activity);
            keyRow.setOrientation(LinearLayout.HORIZONTAL);
            keyRow.setGravity(Gravity.CENTER_VERTICAL);
            aiKeyInput = makeInput("Paste API key…", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            aiKeyInput.setTransformationMethod(PasswordTransformationMethod.getInstance());
            keyRow.addView(aiKeyInput, new LinearLayout.LayoutParams(0, dp(48), 1f));
            aiKeyToggleBtn = pillButton("Show", () -> colors.surfaceHigh, () -> colors.onSurfaceVariant, 11.5f, 12, 10);
            aiKeyToggleBtn.setOnClickListener(v -> {
                aiKeyVisible = !aiKeyVisible;
                aiKeyInput.setTransformationMethod(aiKeyVisible ? null : PasswordTransformationMethod.getInstance());
                aiKeyInput.setSelection(aiKeyInput.getText() != null ? aiKeyInput.getText().length() : 0);
                aiKeyToggleBtn.setText(aiKeyVisible ? "Hide" : "Show");
            });
            LinearLayout.LayoutParams ktLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
            ktLp.leftMargin = dp(8);
            keyRow.addView(aiKeyToggleBtn, ktLp);
            aiFieldsBox.addView(keyRow);

            aiLocalUrlLabel = makeText("Local Server URL", 12f, () -> colors.onSurfaceVariant, true);
            aiLocalUrlLabel.setPadding(0, dp(8), 0, dp(4));
            aiFieldsBox.addView(aiLocalUrlLabel);

            aiLocalUrlInput = makeInput("http://192.168.1.100:11434/v1/chat/completions",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            LinearLayout.LayoutParams luLp = matchWrap();
            luLp.height = dp(48);
            aiFieldsBox.addView(aiLocalUrlInput, luLp);

            TextView modelLbl = makeText("Custom Model (optional)", 12f, () -> colors.onSurfaceVariant, true);
            modelLbl.setPadding(0, dp(8), 0, dp(4));
            aiFieldsBox.addView(modelLbl);

            aiModelInput = makeInput("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            LinearLayout.LayoutParams mdLp = matchWrap();
            mdLp.height = dp(48);
            aiFieldsBox.addView(aiModelInput, mdLp);

            aiCard.addView(aiFieldsBox);

            TextView skipAiBtn = makeText("Skip AI (use smart offline defaults)", 12.5f, () -> colors.primary, true);
            skipAiBtn.setMinimumHeight(dp(48));
            skipAiBtn.setGravity(Gravity.CENTER);
            skipAiBtn.setPadding(dp(8), dp(12), dp(8), dp(4));
            UiKit.attachExpressivePress(skipAiBtn);
            skipAiBtn.setOnClickListener(v -> {
                applyProviderSelection(AiAssistant.PROV_NONE);
                UiKit.jellyPop(v, 0.96f, 0.94f, 220);
            });
            aiCard.addView(skipAiBtn);

            aiInlineErrorBox = new LinearLayout(activity);
            aiInlineErrorBox.setOrientation(LinearLayout.VERTICAL);
            backdrop(aiInlineErrorBox, () -> UiKit.shape(activity, colors.errorContainer, 14));
            aiInlineErrorBox.setPadding(dp(12), dp(10), dp(12), dp(10));
            aiInlineErrorBox.setVisibility(View.GONE);

            aiInlineErrorTv = makeText("", 12.5f, () -> colors.error, false);
            aiInlineErrorBox.addView(aiInlineErrorTv);

            LinearLayout errActions = new LinearLayout(activity);
            errActions.setOrientation(LinearLayout.HORIZONTAL);
            errActions.setPadding(0, dp(8), 0, 0);

            TextView retryAiBtn = pillButton("Retry", () -> colors.surfaceHigh, () -> colors.onSurface, 11.5f, 12, 6);
            retryAiBtn.setOnClickListener(v -> triggerGeneratePlan(false));
            errActions.addView(retryAiBtn);

            TextView offlineBtn = pillButton("Use Offline Defaults", () -> colors.primaryContainer,
                    () -> colors.onPrimaryContainer, 11.5f, 12, 6);
            offlineBtn.setOnClickListener(v -> triggerGeneratePlan(true));
            LinearLayout.LayoutParams obLp = wrapWrap();
            obLp.leftMargin = dp(8);
            errActions.addView(offlineBtn, obLp);

            aiInlineErrorBox.addView(errActions);
            LinearLayout.LayoutParams ebLp = matchWrap();
            ebLp.topMargin = dp(8);
            aiCard.addView(aiInlineErrorBox, ebLp);

            body.addView(aiCard, cardMargin(8));

            refreshHdmiChips();
            refreshMicButton();
            syncPrefsWidgets();

            sv.addView(body);
            return sv;
        }

        private View buildPresetCard(String[] spec) {
            final String id = spec[0];
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(12), dp(12), dp(12));
            UiKit.attachExpressivePress(card);

            TextView t = makeText(spec[1], 14f, () -> colors.onSurface, true);
            TextView s = makeText(spec[2], 11.5f, () -> colors.onSurfaceVariant, false);
            s.setPadding(0, dp(2), 0, 0);
            card.addView(t);
            card.addView(s);

            card.setOnClickListener(v -> {
                applyPreset(id);
                UiKit.jellyPop(v, 0.94f, 0.91f, 280);
            });

            presetCards.put(id, card);
            presetTitles.put(id, t);
            presetSubs.put(id, s);
            return card;
        }

        private void applyPreset(String presetId) {
            prefs.preset = presetId;
            switch (presetId) {
                case "family":
                    prefs.columns = 4;
                    prefs.useWallpaper = true;
                    prefs.wallpaperSeconds = 30;
                    prefs.showRecentlyWatched = true;
                    prefs.optimizeDebloat = true;
                    prefs.adBlockDns = true;
                    prefs.dnsHost = DNS_ADGUARD_FAMILY;
                    break;
                case "cinema":
                    prefs.columns = 5;
                    prefs.useWallpaper = true;
                    prefs.wallpaperSeconds = 60;
                    prefs.showRecentlyWatched = true;
                    prefs.optimizeDebloat = true;
                    prefs.adBlockDns = true;
                    prefs.dnsHost = DNS_ADGUARD;
                    break;
                case "speed":
                    prefs.columns = 4;
                    prefs.useWallpaper = false;
                    prefs.wallpaperSeconds = 60;
                    prefs.showRecentlyWatched = false;
                    prefs.optimizeDebloat = true;
                    prefs.adBlockDns = true;
                    prefs.dnsHost = DNS_ADGUARD;
                    break;
                case "minimal":
                default:
                    prefs.preset = "minimal";
                    prefs.columns = 4;
                    prefs.useWallpaper = true;
                    prefs.wallpaperSeconds = 45;
                    prefs.showRecentlyWatched = false;
                    prefs.optimizeDebloat = true;
                    prefs.adBlockDns = true;
                    prefs.dnsHost = DNS_ADGUARD;
                    break;
            }
            syncPrefsWidgets();
        }

        private void syncPrefsWidgets() {
            for (Map.Entry<String, View> e : presetCards.entrySet()) {
                boolean active = e.getKey().equals(prefs.preset);
                backdrop(e.getValue(), () -> active
                        ? UiKit.outlined(activity, colors.primaryContainer, 18, colors.primary, 1.5f)
                        : UiKit.outlined(activity, colors.surfaceContainer, 18,
                                UiKit.Colors.applyAlpha(colors.outlineVariant, 0x66), 1f));
                tint(presetTitles.get(e.getKey()), () -> active ? colors.onPrimaryContainer : colors.onSurface);
                tint(presetSubs.get(e.getKey()), () -> active
                        ? colors.onPrimaryContainer
                        : colors.onSurfaceVariant);
            }
            updateChipGroup(langChips, prefs.voiceLang);
            if (colSeg != null) {
                int idx = Math.max(0, Math.min(2, prefs.columns - 4));
                colSeg.setSelectedIndex(idx, colSeg.isLaidOut());
            }
            if (wallpaperSwitch != null) wallpaperSwitch.setChecked(prefs.useWallpaper);
            if (wallpaperSeek != null) {
                int clamped = Math.max(10, Math.min(120, prefs.wallpaperSeconds));
                wallpaperSeek.setProgress(Math.round((clamped - 10) / 5f));
                wallpaperSecVal.setText(clamped + "s");
            }
            updateWallpaperControlsState();
            if (recentsSwitch != null) recentsSwitch.setChecked(prefs.showRecentlyWatched);
            if (defaultHomeSwitch != null) defaultHomeSwitch.setChecked(prefs.setDefaultHome);
            if (debloatSwitch != null) debloatSwitch.setChecked(prefs.optimizeDebloat);
            if (dnsSwitch != null) dnsSwitch.setChecked(prefs.adBlockDns);
            updateDnsChipsState();
            updateChipGroup(providerChipViews, prefs.aiProvider);
            updateAiFieldsVisibility();
        }

        private void updateWallpaperControlsState() {
            boolean en = prefs.useWallpaper;
            if (wallpaperSeek != null) {
                wallpaperSeek.setEnabled(en);
                wallpaperSeek.setAlpha(en ? 1f : 0.4f);
            }
            if (wallpaperSecVal != null) wallpaperSecVal.setAlpha(en ? 1f : 0.4f);
        }

        private void updateDnsChipsState() {
            if (dnsChips != null) dnsChips.setAlpha(prefs.adBlockDns ? 1f : 0.45f);
            for (TextView tv : dnsChipViews.values()) tv.setEnabled(prefs.adBlockDns);
            updateChipGroup(dnsChipViews, prefs.dnsHost);
        }

        private void refreshMicButton() {
            if (micPermBtn == null) return;
            boolean has = false;
            try {
                has = host.hasMicPermission();
            } catch (Exception ignored) {
            }
            micPermBtn.setVisibility(has ? View.GONE : View.VISIBLE);
        }

        private void refreshHdmiChips() {
            if (hdmiChips == null) return;
            hdmiChips.removeAllViews();
            List<String> inputs = (lastSummary != null && !lastSummary.hdmiInputs.isEmpty())
                    ? lastSummary.hdmiInputs
                    : Arrays.asList("HDMI1", "HDMI2", "HDMI3");
            final Map<String, TextView> map = new LinkedHashMap<>();

            TextView noneChip = selectableChip("None");
            noneChip.setOnClickListener(v -> {
                prefs.quickHdmiInput = "";
                updateChipGroup(map, "");
                UiKit.jellyPop(v, 0.94f, 0.92f, 220);
            });
            map.put("", noneChip);
            hdmiChips.addView(noneChip);

            for (String inp : inputs) {
                TextView chip = selectableChip(inp);
                chip.setOnClickListener(v -> {
                    prefs.quickHdmiInput = inp;
                    updateChipGroup(map, inp);
                    String curLbl = hdmiLabelInput.getText() != null ? hdmiLabelInput.getText().toString().trim() : "";
                    if (curLbl.isEmpty()) {
                        String low = inp.toLowerCase(Locale.US);
                        if (low.contains("3") || low.contains("cctv") || low.contains("nvr")) {
                            hdmiLabelInput.setText("CCTV");
                        } else if (inp.length() <= 5) {
                            hdmiLabelInput.setText(inp.toUpperCase(Locale.US));
                        }
                    }
                    UiKit.jellyPop(v, 0.94f, 0.92f, 220);
                });
                map.put(inp, chip);
                hdmiChips.addView(chip);
            }
            if (!map.containsKey(prefs.quickHdmiInput)) prefs.quickHdmiInput = "";
            updateChipGroup(map, prefs.quickHdmiInput);
        }

        private void onProviderChipClicked(String providerId) {
            if (providerId.equals(prefs.aiProvider)) return;
            if (AiAssistant.PROV_OLLAMA.equals(providerId)) {
                try {
                    host.onShowOllamaMeme(() -> safeUi(() -> applyProviderSelection(AiAssistant.PROV_OLLAMA)));
                } catch (Exception e) {
                    applyProviderSelection(AiAssistant.PROV_OLLAMA);
                }
                return;
            }
            applyProviderSelection(providerId);
        }

        private void applyProviderSelection(String providerId) {
            // Persist current edits before switching away
            saveCurrentAiInputsIfReady();
            prefs.aiProvider = providerId;
            prefs.skipAi = AiAssistant.PROV_NONE.equals(providerId);
            loadProviderIntoPrefs(providerId);
            updateChipGroup(providerChipViews, providerId);
            updateAiFieldsVisibility();
            if (aiInlineErrorBox != null) aiInlineErrorBox.setVisibility(View.GONE);
            View chip = providerChipViews.get(providerId);
            if (chip != null) UiKit.jellyPop(chip, 0.94f, 0.92f, 240);
        }

        private void loadProviderIntoPrefs(String providerId) {
            AiAssistant.Config cfg = null;
            try {
                cfg = host.loadAiConfig(providerId);
            } catch (Exception ignored) {
            }
            if (cfg == null) cfg = new AiAssistant.Config(providerId, "", "", "");
            prefs.aiKey = safe(cfg.apiKey);
            prefs.aiModel = safe(cfg.customModel);
            prefs.aiLocalUrl = safe(cfg.localUrl);
            prefs.skipAi = AiAssistant.PROV_NONE.equals(providerId);

            if (aiKeyInput != null) aiKeyInput.setText(prefs.aiKey);
            if (aiModelInput != null) aiModelInput.setText(prefs.aiModel);
            if (aiLocalUrlInput != null) aiLocalUrlInput.setText(prefs.aiLocalUrl);
        }

        private void updateAiFieldsVisibility() {
            if (aiFieldsBox == null) return;
            AiAssistant.ProviderMeta meta = AiAssistant.metaFor(prefs.aiProvider);
            boolean none = AiAssistant.PROV_NONE.equals(prefs.aiProvider);
            aiFieldsBox.setVisibility(none ? View.GONE : View.VISIBLE);
            if (none) return;

            aiKeyInput.setHint(meta.keyHint.isEmpty() ? "Optional API token…" : meta.keyHint);
            aiModelInput.setHint(meta.defaultModelFast.isEmpty() ? "Default model" : meta.defaultModelFast);
            int localVis = meta.isLocal ? View.VISIBLE : View.GONE;
            aiLocalUrlLabel.setVisibility(localVis);
            aiLocalUrlInput.setVisibility(localVis);
        }

        private void saveCurrentAiInputsIfReady() {
            if (aiKeyInput == null || AiAssistant.PROV_NONE.equals(prefs.aiProvider)) return;
            prefs.aiKey = safeText(aiKeyInput);
            prefs.aiModel = safeText(aiModelInput);
            prefs.aiLocalUrl = safeText(aiLocalUrlInput);
            try {
                host.saveAiConfig(prefs.aiProvider, prefs.aiKey, prefs.aiModel, prefs.aiLocalUrl);
            } catch (Exception ignored) {
            }
        }

        private void collectPrefsFromUi() {
            prefs.greetingName = safeText(greetingInput);
            prefs.quickHdmiName = safeText(hdmiLabelInput);
            if (prefs.quickHdmiName.length() > 5) prefs.quickHdmiName = prefs.quickHdmiName.substring(0, 5);
            prefs.skipAi = AiAssistant.PROV_NONE.equals(prefs.aiProvider);
            if (!prefs.skipAi) {
                prefs.aiKey = safeText(aiKeyInput);
                prefs.aiModel = safeText(aiModelInput);
                prefs.aiLocalUrl = safeText(aiLocalUrlInput);
                try {
                    host.saveAiConfig(prefs.aiProvider, prefs.aiKey, prefs.aiModel, prefs.aiLocalUrl);
                } catch (Exception ignored) {
                }
            }
        }

        private void triggerGeneratePlan(boolean forceOffline) {
            if (generatingPlan) return;
            collectPrefsFromUi();
            aiInlineErrorBox.setVisibility(View.GONE);

            PrefsInput snapshot = clonePrefs(prefs);
            if (forceOffline) {
                snapshot.skipAi = true;
                snapshot.aiProvider = AiAssistant.PROV_NONE;
            }

            final int token = ++planToken;
            generatingPlan = true;
            thinkingStatusTv.setText(snapshot.skipAi
                    ? "Building smart offline defaults…"
                    : ("Asking " + AiAssistant.metaFor(snapshot.aiProvider).shortLabel + "…"));
            thinkingSubTv.setText("Tailoring your dock, grid & safe speed tweaks");
            thinkingOverlay.setVisibility(View.VISIBLE);
            thinkingOverlay.setAlpha(0f);
            thinkingOverlay.animate().alpha(1f).setDuration(180).start();
            thinkingRing.start();
            if (generateBtn != null) generateBtn.setEnabled(false);

            final PlanSink sink = new PlanSink() {
                @Override
                public void onStatus(String message) {
                    safeUi(() -> {
                        if (token != planToken) return;
                        if (message != null && !message.trim().isEmpty()) {
                            thinkingSubTv.setText(message.trim());
                        }
                    });
                }

                @Override
                public void onReady(UiPlan plan) {
                    safeUi(() -> {
                        if (token != planToken) return;
                        hideThinkingOverlay();
                        currentPlan = normalizePlan(plan != null ? plan : new UiPlan());
                        currentPlan.setDefaultHome = prefs.setDefaultHome;
                        goToStep(3);
                    });
                }

                @Override
                public void onError(String message) {
                    safeUi(() -> {
                        if (token != planToken) return;
                        hideThinkingOverlay();
                        String err = nonEmpty(message, "Could not generate a plan right now.");
                        aiInlineErrorTv.setText(err);
                        aiInlineErrorBox.setVisibility(View.VISIBLE);
                        if (currentStep == 2) {
                            UiKit.jellyEnter(aiInlineErrorBox, 0, 6f);
                        }
                    });
                }
            };

            try {
                host.generatePlan(snapshot, sink);
            } catch (Exception e) {
                sink.onError(safe(e.getMessage()));
            }
        }

        private void cancelPlanGeneration() {
            planToken++;
            hideThinkingOverlay();
        }

        private void hideThinkingOverlay() {
            generatingPlan = false;
            thinkingRing.stop();
            thinkingOverlay.setVisibility(View.GONE);
            if (generateBtn != null) generateBtn.setEnabled(true);
        }

        private FrameLayout buildThinkingOverlay() {
            FrameLayout overlay = new FrameLayout(activity);
            backdrop(overlay, () -> new ColorDrawable(UiKit.Colors.applyAlpha(colors.surface, 0xE6)));
            overlay.setClickable(true);
            overlay.setFocusable(true);

            LinearLayout card = makeCard(24, () -> colors.surfaceContainer);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(26), dp(26), dp(26), dp(22));
            backdrop(card, () -> UiKit.outlined(activity, colors.surfaceContainer, 24,
                    UiKit.Colors.applyAlpha(colors.primary, 0x55), 1.2f));

            thinkingRing = new ProgressRingView(activity, colors);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(dp(56), dp(56));
            rLp.bottomMargin = dp(16);
            card.addView(thinkingRing, rLp);

            thinkingStatusTv = makeText("Building your TV plan…", 16f, () -> colors.onSurface, true);
            thinkingStatusTv.setGravity(Gravity.CENTER);
            card.addView(thinkingStatusTv);

            thinkingSubTv = makeText("Checking installed apps & safety rules", 12.5f, () -> colors.onSurfaceVariant, false);
            thinkingSubTv.setGravity(Gravity.CENTER);
            thinkingSubTv.setPadding(0, dp(5), 0, dp(16));
            card.addView(thinkingSubTv);

            TextView cancelBtn = pillButton("Cancel", () -> colors.surfaceHigh, () -> colors.onSurface, 12.5f, 18, 9);
            cancelBtn.setOnClickListener(v -> cancelPlanGeneration());
            card.addView(cancelBtn);

            FrameLayout.LayoutParams cLp = new FrameLayout.LayoutParams(
                    dp(290), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            overlay.addView(card, cLp);
            return overlay;
        }

        // ------------------------------------------------------------ Step 3: Review & Toggle Preview

        private View buildStep3Review() {
            ScrollView sv = makeScroll();
            reviewContent = makeScrollBody();
            sv.addView(reviewContent);
            return sv;
        }

        private void rebuildReviewContent() {
            if (reviewContent == null) return;
            reviewContent.removeAllViews();
            if (currentPlan == null) currentPlan = normalizePlan(new UiPlan());
            final UiPlan plan = currentPlan;

            // Source Badge + Title
            LinearLayout headRow = new LinearLayout(activity);
            headRow.setOrientation(LinearLayout.HORIZONTAL);
            headRow.setGravity(Gravity.CENTER_VERTICAL);
            headRow.addView(makeText("Review Your Plan", 22f, () -> colors.onSurface, true),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            boolean isAi = plan.source != null && plan.source.toLowerCase(Locale.US).startsWith("ai");
            String badgeTxt = isAi
                    ? ("✨ " + formatAiSource(plan.source))
                    : "⚡ Offline Smart Defaults";
            TextView srcBadge = infoChip(badgeTxt,
                    () -> isAi ? colors.primaryContainer : colors.secondaryContainer,
                    () -> isAi ? colors.onPrimaryContainer : colors.onSecondaryContainer);
            headRow.addView(srcBadge);
            reviewContent.addView(headRow, cardMargin(10));

            // Summary Card
            LinearLayout sumCard = makeCard(20, () -> colors.surfaceContainer);
            String sumText = nonEmpty(plan.summary,
                    "Ready to apply your personalized launcher layout and safe performance tweaks.");
            TextView sumTv = makeText(sumText, 13.5f, () -> colors.onSurface, false);
            sumTv.setLineSpacing(dp(2), 1.08f);
            sumCard.addView(sumTv);

            ChipFlowLayout metaChips = new ChipFlowLayout(activity, dp(6), dp(6));
            if (!safe(plan.greetingName).isEmpty()) {
                metaChips.addView(infoChip("Hi " + plan.greetingName, () -> colors.surfaceHigh, () -> colors.onSurfaceVariant));
            }
            metaChips.addView(infoChip(plan.columns + "-col Grid", () -> colors.surfaceHigh, () -> colors.onSurfaceVariant));
            metaChips.addView(infoChip(plan.useWallpaper
                    ? ("Wallpapers " + plan.wallpaperSeconds + "s")
                    : "Wallpapers Off", () -> colors.surfaceHigh, () -> colors.onSurfaceVariant));
            metaChips.addView(infoChip(plan.setDefaultHome
                    ? "Default Home: Rox"
                    : "Default Home: Keep current",
                    () -> plan.setDefaultHome ? colors.primaryContainer : colors.surfaceHigh,
                    () -> plan.setDefaultHome ? colors.onPrimaryContainer : colors.onSurfaceVariant));
            if (!safe(plan.quickHdmiInput).isEmpty()) {
                String lbl = safe(plan.quickHdmiName).isEmpty() ? plan.quickHdmiInput : plan.quickHdmiName;
                metaChips.addView(infoChip("Quick " + lbl, () -> colors.surfaceHigh, () -> colors.onSurfaceVariant));
            }
            LinearLayout.LayoutParams mcLp = matchWrap();
            mcLp.topMargin = dp(10);
            sumCard.addView(metaChips, mcLp);
            reviewContent.addView(sumCard, cardMargin(10));

            // Rejected safety notes collapsible chip
            if (!plan.rejectedNotes.isEmpty()) {
                final LinearLayout notesWrap = new LinearLayout(activity);
                notesWrap.setOrientation(LinearLayout.VERTICAL);

                final int n = plan.rejectedNotes.size();
                final TextView warnChip = pillButton(
                        "🛡 " + n + " unsafe suggestion" + (n == 1 ? "" : "s")
                                + (rejectedExpanded ? " blocked  ▴" : " blocked  ▾"),
                        () -> colors.warningBg, () -> colors.warningFg, 12f, 13, 8);
                final LinearLayout notesList = makeCard(16, () -> UiKit.Colors.applyAlpha(colors.warningBg, 0xCC));
                notesList.setVisibility(rejectedExpanded ? View.VISIBLE : View.GONE);
                for (String note : plan.rejectedNotes) {
                    TextView nt = makeText("• " + note, 12f, () -> colors.warningFg, false);
                    nt.setPadding(0, dp(2), 0, dp(2));
                    notesList.addView(nt);
                }
                warnChip.setOnClickListener(v -> {
                    rejectedExpanded = !rejectedExpanded;
                    notesList.setVisibility(rejectedExpanded ? View.VISIBLE : View.GONE);
                    warnChip.setText("🛡 " + n + " unsafe suggestion" + (n == 1 ? "" : "s")
                            + (rejectedExpanded ? " blocked  ▴" : " blocked  ▾"));
                    if (rejectedExpanded) UiKit.jellyEnter(notesList, 0, 5f);
                });
                notesWrap.addView(warnChip, wrapWrap());
                LinearLayout.LayoutParams nlLp = matchWrap();
                nlLp.topMargin = dp(6);
                notesWrap.addView(notesList, nlLp);
                reviewContent.addView(notesWrap, cardMargin(12));
            }

            // Inline export / feedback banner
            reviewToastTv = makeText("", 12.5f, () -> colors.green, true);
            reviewToastTv.setVisibility(View.GONE);
            reviewToastTv.setPadding(dp(4), 0, dp(4), dp(8));
            reviewContent.addView(reviewToastTv);

            // Dock Order Card
            LinearLayout dockCard = makeCard(20, () -> colors.surfaceContainer);
            LinearLayout dockHead = new LinearLayout(activity);
            dockHead.setOrientation(LinearLayout.HORIZONTAL);
            dockHead.setGravity(Gravity.CENTER_VERTICAL);
            dockHead.addView(makeText("Dock Apps (" + plan.dockPackages.size() + ")", 14f, () -> colors.onSurface, true),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView addDockBtn = pillButton("+ Add App", () -> colors.primaryContainer, () -> colors.onPrimaryContainer, 11.5f, 12, 6);
            addDockBtn.setOnClickListener(v -> openAppPicker("Add App to Dock", plan.dockPackages, pkg -> {
                plan.dockPackages.add(pkg);
                plan.hiddenPackages.remove(pkg);
                rebuildReviewContent();
            }));
            dockHead.addView(addDockBtn);
            dockCard.addView(dockHead);

            if (plan.dockPackages.isEmpty()) {
                TextView emptyDock = makeText("No apps pinned yet. Tap + Add App to pin favorites.",
                        12.5f, () -> colors.onSurfaceVariant, false);
                emptyDock.setPadding(0, dp(10), 0, dp(2));
                dockCard.addView(emptyDock);
            } else {
                LinearLayout dockList = new LinearLayout(activity);
                dockList.setOrientation(LinearLayout.VERTICAL);
                dockList.setPadding(0, dp(10), 0, 0);
                for (int i = 0; i < plan.dockPackages.size(); i++) {
                    final int idx = i;
                    final String pkg = plan.dockPackages.get(i);
                    dockList.addView(buildDockRow(plan, pkg, idx), itemSpacing(6));
                }
                dockCard.addView(dockList);
            }
            reviewContent.addView(dockCard, cardMargin(12));

            // Hidden Grid Apps Card (collapsible)
            LinearLayout hiddenCard = makeCard(20, () -> colors.surfaceContainer);
            final TextView hiddenToggle = makeText(
                    "Hidden from Grid (" + plan.hiddenPackages.size() + (hiddenExpanded ? ")  ▴" : ")  ▾"),
                    14f, () -> colors.onSurface, true);
            hiddenToggle.setGravity(Gravity.CENTER_VERTICAL);
            hiddenToggle.setMinimumHeight(dp(48));
            hiddenCard.addView(hiddenToggle);

            final LinearLayout hiddenBody = new LinearLayout(activity);
            hiddenBody.setOrientation(LinearLayout.VERTICAL);
            hiddenBody.setVisibility(hiddenExpanded ? View.VISIBLE : View.GONE);
            hiddenBody.setPadding(0, dp(10), 0, 0);

            TextView hiddenHint = makeText("Tap a chip to show it again on the TV Home grid.",
                    12f, () -> colors.onSurfaceVariant, false);
            hiddenHint.setPadding(0, 0, 0, dp(8));
            hiddenBody.addView(hiddenHint);

            ChipFlowLayout hiddenFlow = new ChipFlowLayout(activity, dp(7), dp(7));
            for (String pkg : new ArrayList<>(plan.hiddenPackages)) {
                TextView chip = pillButton(resolveLabel(plan, pkg) + "  ✕",
                        () -> colors.surfaceHigh, () -> colors.onSurface, 12f, 11, 7);
                chip.setOnClickListener(v -> {
                    plan.hiddenPackages.remove(pkg);
                    rebuildReviewContent();
                });
                hiddenFlow.addView(chip);
            }
            TextView addHiddenBtn = pillButton("+ Hide App",
                    () -> colors.secondaryContainer, () -> colors.onSecondaryContainer, 11.5f, 11, 7);
            addHiddenBtn.setOnClickListener(v -> openAppPicker("Hide App from Grid", plan.hiddenPackages, pkg -> {
                plan.hiddenPackages.add(pkg);
                plan.dockPackages.remove(pkg);
                rebuildReviewContent();
            }));
            hiddenFlow.addView(addHiddenBtn);
            hiddenBody.addView(hiddenFlow);

            hiddenToggle.setOnClickListener(v -> {
                hiddenExpanded = !hiddenExpanded;
                hiddenBody.setVisibility(hiddenExpanded ? View.VISIBLE : View.GONE);
                hiddenToggle.setText("Hidden from Grid (" + plan.hiddenPackages.size() + (hiddenExpanded ? ")  ▴" : ")  ▾"));
                if (hiddenExpanded) UiKit.jellyEnter(hiddenBody, 0, 5f);
            });
            hiddenCard.addView(hiddenBody);
            reviewContent.addView(hiddenCard, cardMargin(12));

            // System Optimizations Preview Card
            LinearLayout sysCard = makeCard(20, () -> colors.surfaceContainer);
            sysCard.addView(makeText("System Optimizations", 14f, () -> colors.onSurface, true));

            TextView animLbl = makeText("Animation Scale", 12.5f, () -> colors.onSurfaceVariant, true);
            animLbl.setPadding(0, dp(10), 0, dp(6));
            sysCard.addView(animLbl);

            SlidingSegView animSeg = new SlidingSegView(activity,
                    new String[]{"0x", "0.5x", "1x"},
                    colors.surfaceHighest, colors.primary,
                    colors.onPrimary, colors.onSurfaceVariant,
                    13f, 4f,
                    idx -> plan.animScale = idx == 0 ? 0.0f : (idx == 1 ? 0.5f : 1.0f));
            int animIdx = plan.animScale <= 0.1f ? 0 : (plan.animScale <= 0.75f ? 1 : 2);
            animSeg.setSelectedIndex(animIdx, false);
            sysCard.addView(animSeg, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

            makeSwitchRow(sysCard, "Clear App Caches", "Frees temporary space safely without signing you out",
                    plan.trimCaches, checked -> plan.trimCaches = checked);

            final String[] lastDnsHost = {allowlistedDns(plan.privateDnsHost)};
            final TextView[] dnsSubRef = new TextView[1];
            Switch planDnsSw = makeSwitchRowWithSub(sysCard, "Private DNS",
                    plan.enableAdBlockDns ? lastDnsHost[0] : "Off (default TV DNS)",
                    plan.enableAdBlockDns,
                    checked -> {
                        plan.enableAdBlockDns = checked;
                        if (checked) {
                            plan.privateDnsHost = allowlistedDns(lastDnsHost[0]);
                            lastDnsHost[0] = plan.privateDnsHost;
                        } else {
                            if (!safe(plan.privateDnsHost).isEmpty()) {
                                lastDnsHost[0] = allowlistedDns(plan.privateDnsHost);
                            }
                            plan.privateDnsHost = "";
                        }
                        if (dnsSubRef[0] != null) {
                            dnsSubRef[0].setText(checked ? plan.privateDnsHost : "Off (default TV DNS)");
                        }
                    }, dnsSubRef);
            if (plan.enableAdBlockDns && safe(plan.privateDnsHost).isEmpty()) {
                plan.privateDnsHost = lastDnsHost[0];
                planDnsSw.setChecked(true);
            }
            reviewContent.addView(sysCard, cardMargin(12));

            // Optional TV Apps Card (on-demand download; keeps phone APK compact)
            LinearLayout optAppsCard = makeCard(20, () -> colors.surfaceContainer);
            optAppsCard.addView(makeText("Optional TV Apps", 14f, () -> colors.onSurface, true));
            TextView optAppsSub = makeText("Downloaded on-demand over HTTPS during setup (never bundled in phone APK).",
                    12f, () -> colors.onSurfaceVariant, false);
            optAppsSub.setPadding(0, dp(2), 0, dp(4));
            optAppsCard.addView(optAppsSub);

            String mrowserSub = plan.mrowserAlreadyInstalled
                    ? "Already installed — will configure as default browser"
                    : "Downloads latest official APK (~5 MB) and sets as default browser. If Play Protect prompts on TV, choose Install anyway.";
            makeSwitchRow(optAppsCard, "Install mrowser — Default TV Browser", mrowserSub,
                    plan.installMrowser, checked -> plan.installMrowser = checked);
            ChipFlowLayout mrowserChips = new ChipFlowLayout(activity, dp(6), dp(4));
            String mrowserAiBadge = AppPlaybookStore.badgeFor(activity, TvPersonalizePlan.MROWSER_PKG);
            boolean mrowserFull = AppPlaybookStore.BADGE_FULL_AI.equals(mrowserAiBadge);
            mrowserChips.addView(infoChip(mrowserAiBadge,
                    () -> mrowserFull ? colors.primaryContainer : colors.surfaceHigh,
                    () -> mrowserFull ? colors.onPrimaryContainer : colors.onSurfaceVariant));
            if (!plan.mrowserAlreadyInstalled) {
                mrowserChips.addView(infoChip(TvProvisioner.BADGE_HASH_UNVERIFIED,
                        () -> colors.warningBg, () -> colors.warningFg));
            }
            LinearLayout.LayoutParams mrcLp = matchWrap();
            mrcLp.bottomMargin = dp(6);
            optAppsCard.addView(mrowserChips, mrcLp);

            String kodiSub;
            if (plan.kodiAlreadyInstalled) {
                kodiSub = "Already installed — will verify storage/file access";
            } else if (plan.lowStorageForKodi) {
                kodiSub = "Unchecked: only " + plan.storageFreeMb
                        + " MB free on TV (< 250 MB). Toggle ON to install anyway.";
            } else {
                kodiSub = "Downloads latest stable APK for TV CPU (~65 MB) with file access";
            }
            makeSwitchRow(optAppsCard, "Install Kodi — Media & File Explorer", kodiSub,
                    plan.installKodi, checked -> plan.installKodi = checked);
            ChipFlowLayout kodiChips = new ChipFlowLayout(activity, dp(6), dp(4));
            String kodiAiBadge = AppPlaybookStore.badgeFor(activity, TvPersonalizePlan.KODI_PKG);
            boolean kodiFull = AppPlaybookStore.BADGE_FULL_AI.equals(kodiAiBadge);
            kodiChips.addView(infoChip(kodiAiBadge,
                    () -> kodiFull ? colors.primaryContainer : colors.surfaceHigh,
                    () -> kodiFull ? colors.onPrimaryContainer : colors.onSurfaceVariant));
            if (!plan.kodiAlreadyInstalled) {
                kodiChips.addView(infoChip(TvProvisioner.BADGE_HASH_UNVERIFIED,
                        () -> colors.warningBg, () -> colors.warningFg));
            }
            optAppsCard.addView(kodiChips, matchWrap());
            reviewContent.addView(optAppsCard, cardMargin(12));

            // Detected Pre-installed TV Apps · Rox AI Compatibility Card (zero duplicate package lists)
            if (lastSummary != null && !lastSummary.installedApps.isEmpty()) {
                LinearLayout compatCard = makeCard(20, () -> colors.surfaceContainer);
                LinearLayout compatHead = new LinearLayout(activity);
                compatHead.setOrientation(LinearLayout.HORIZONTAL);
                compatHead.setGravity(Gravity.CENTER_VERTICAL);
                compatHead.addView(makeText("TV Apps · AI Compatibility", 14f, () -> colors.onSurface, true),
                        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                int fullCount = 0;
                for (UiApp app : lastSummary.installedApps) {
                    if (AppPlaybookStore.BADGE_FULL_AI.equals(AppPlaybookStore.badgeFor(activity, app.pkg))) {
                        fullCount++;
                    }
                }
                compatHead.addView(infoChip(fullCount + " " + AppPlaybookStore.BADGE_FULL_AI,
                        () -> colors.primaryContainer, () -> colors.onPrimaryContainer));
                compatCard.addView(compatHead);

                List<UiApp> displayApps = new ArrayList<>();
                int hiddenSysCount = 0;
                for (UiApp app : lastSummary.installedApps) {
                    boolean hasPb = AppPlaybookStore.hasPlaybook(activity, app.pkg);
                    if (compatShowAllSystem || !app.isSystem || hasPb) {
                        displayApps.add(app);
                    } else {
                        hiddenSysCount++;
                    }
                }
                Collections.sort(displayApps, (a, b) -> {
                    boolean af = AppPlaybookStore.BADGE_FULL_AI.equals(AppPlaybookStore.badgeFor(activity, a.pkg));
                    boolean bf = AppPlaybookStore.BADGE_FULL_AI.equals(AppPlaybookStore.badgeFor(activity, b.pkg));
                    if (af != bf) return af ? -1 : 1;
                    if (a.isSystem != b.isSystem) return a.isSystem ? 1 : -1;
                    return a.label.compareToIgnoreCase(b.label);
                });
                LinearLayout compatList = new LinearLayout(activity);
                compatList.setOrientation(LinearLayout.VERTICAL);
                compatList.setPadding(0, dp(8), 0, 0);
                for (UiApp app : displayApps) {
                    LinearLayout crow = new LinearLayout(activity);
                    crow.setOrientation(LinearLayout.HORIZONTAL);
                    crow.setGravity(Gravity.CENTER_VERTICAL);
                    backdrop(crow, () -> UiKit.shape(activity, colors.surfaceLow, 12));
                    crow.setPadding(dp(10), dp(7), dp(10), dp(7));
                    LinearLayout cmeta = new LinearLayout(activity);
                    cmeta.setOrientation(LinearLayout.VERTICAL);
                    cmeta.addView(makeText(app.label, 12.5f, () -> colors.onSurface, true));
                    TextView cp = makeText(app.pkg, 10.5f, () -> colors.onSurfaceMuted, false);
                    cp.setSingleLine(true);
                    cp.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    cmeta.addView(cp);
                    crow.addView(cmeta, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    String ab = AppPlaybookStore.badgeFor(activity, app.pkg);
                    boolean isFull = AppPlaybookStore.BADGE_FULL_AI.equals(ab);
                    crow.addView(infoChip(ab,
                            () -> isFull ? colors.primaryContainer : colors.surfaceHigh,
                            () -> isFull ? colors.onPrimaryContainer : colors.onSurfaceVariant));
                    compatList.addView(crow, itemSpacing(5));
                }
                compatCard.addView(compatList);
                if (hiddenSysCount > 0 || compatShowAllSystem) {
                    TextView toggleSys = pillButton(
                            compatShowAllSystem ? "Show user & supported apps only"
                                    : ("Show all " + lastSummary.installedApps.size() + " TV packages"),
                            () -> colors.surfaceHigh, () -> colors.onSurfaceVariant, 11.5f, 12, 7);
                    toggleSys.setGravity(Gravity.CENTER);
                    toggleSys.setOnClickListener(v -> {
                        compatShowAllSystem = !compatShowAllSystem;
                        rebuildReviewContent();
                    });
                    LinearLayout.LayoutParams tsLp = matchWrap();
                    tsLp.topMargin = dp(8);
                    compatCard.addView(toggleSys, tsLp);
                }
                reviewContent.addView(compatCard, cardMargin(12));
            }

            // Reversible App Disable List
            LinearLayout disCard = makeCard(20, () -> colors.surfaceContainer);
            LinearLayout disHead = new LinearLayout(activity);
            disHead.setOrientation(LinearLayout.HORIZONTAL);
            disHead.setGravity(Gravity.CENTER_VERTICAL);
            disHead.addView(makeText("Apps to Disable", 14f, () -> colors.onSurface, true),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView scanBloatBtn = pillButton("Scan Bloatware",
                    () -> colors.secondaryContainer, () -> colors.onSecondaryContainer, 11.5f, 11, 6);
            scanBloatBtn.setOnClickListener(v -> host.openBloatScanner(activeHost, activePort, () -> {}));
            LinearLayout.LayoutParams sbBtnLp = wrapWrap();
            sbBtnLp.rightMargin = dp(6);
            disHead.addView(scanBloatBtn, sbBtnLp);
            final TextView disCountTv = makeText(countSelectedDisables(plan) + " selected",
                    11.5f, () -> colors.onSurfaceVariant, true);
            disHead.addView(disCountTv);
            disCard.addView(disHead);

            if (plan.disableItems.isEmpty()) {
                TextView none = makeText("No apps suggested to disable — existing apps stay untouched.",
                        12.5f, () -> colors.onSurfaceVariant, false);
                none.setPadding(0, dp(8), 0, dp(2));
                disCard.addView(none);
            } else {
                LinearLayout disList = new LinearLayout(activity);
                disList.setOrientation(LinearLayout.VERTICAL);
                disList.setPadding(0, dp(10), 0, 0);
                for (UiDisableItem item : plan.disableItems) {
                    disList.addView(buildDisableRow(item, () ->
                            disCountTv.setText(countSelectedDisables(plan) + " selected · reversible")),
                            itemSpacing(7));
                }
                disCard.addView(disList);
            }
            reviewContent.addView(disCard, cardMargin(10));

            // Quick utility row (Regenerate & Export)
            LinearLayout utilRow = new LinearLayout(activity);
            utilRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView regenBtn = pillButton("Regenerate Plan", () -> colors.surfaceHigh, () -> colors.onSurface, 12.5f, 14, 10);
            regenBtn.setGravity(Gravity.CENTER);
            regenBtn.setOnClickListener(v -> goToStep(2));
            utilRow.addView(regenBtn, weightLp(0, 5));

            TextView exportBtn = pillButton("Export Profile", () -> colors.secondaryContainer,
                    () -> colors.onSecondaryContainer, 12.5f, 14, 10);
            exportBtn.setGravity(Gravity.CENTER);
            exportBtn.setOnClickListener(v -> runExportProfile(reviewToastTv));
            utilRow.addView(exportBtn, weightLp(5, 0));
            reviewContent.addView(utilRow, cardMargin(8));
        }

        private View buildDockRow(UiPlan plan, String pkg, int idx) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            backdrop(row, () -> UiKit.shape(activity, colors.surfaceLow, 14));
            row.setPadding(dp(12), dp(9), dp(8), dp(9));

            LinearLayout meta = new LinearLayout(activity);
            meta.setOrientation(LinearLayout.VERTICAL);
            meta.addView(makeText(resolveLabel(plan, pkg), 13.5f, () -> colors.onSurface, true));
            TextView pkTv = makeText(pkg, 11f, () -> colors.onSurfaceMuted, false);
            pkTv.setSingleLine(true);
            pkTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            meta.addView(pkTv);
            row.addView(meta, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            String dockBadge = AppPlaybookStore.badgeFor(activity, pkg);
            boolean dockFull = AppPlaybookStore.BADGE_FULL_AI.equals(dockBadge);
            TextView badgeTv = infoChip(dockBadge,
                    () -> dockFull ? colors.primaryContainer : colors.surfaceHigh,
                    () -> dockFull ? colors.onPrimaryContainer : colors.onSurfaceVariant);
            LinearLayout.LayoutParams bdLp = wrapWrap();
            bdLp.rightMargin = dp(4);
            meta.addView(badgeTv, bdLp);

            TextView upBtn = miniActionBtn("▲", idx > 0);
            upBtn.setContentDescription("Move app up");
            upBtn.setOnClickListener(v -> {
                if (idx <= 0) return;
                Collections.swap(plan.dockPackages, idx, idx - 1);
                rebuildReviewContent();
            });
            row.addView(upBtn, miniLp());

            TextView downBtn = miniActionBtn("▼", idx < plan.dockPackages.size() - 1);
            downBtn.setContentDescription("Move app down");
            downBtn.setOnClickListener(v -> {
                if (idx >= plan.dockPackages.size() - 1) return;
                Collections.swap(plan.dockPackages, idx, idx + 1);
                rebuildReviewContent();
            });
            row.addView(downBtn, miniLp());

            TextView rmBtn = miniActionBtn("✕", true);
            rmBtn.setContentDescription("Remove from dock");
            tint(rmBtn, () -> colors.error);
            rmBtn.setOnClickListener(v -> {
                plan.dockPackages.remove(idx);
                rebuildReviewContent();
            });
            row.addView(rmBtn, miniLp());
            return row;
        }

        private View buildDisableRow(UiDisableItem item, Runnable onToggle) {
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            backdrop(card, () -> UiKit.shape(activity, colors.surfaceLow, 14));
            card.setPadding(dp(12), dp(10), dp(10), dp(10));

            LinearLayout top = new LinearLayout(activity);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout meta = new LinearLayout(activity);
            meta.setOrientation(LinearLayout.VERTICAL);
            meta.addView(makeText(item.label, 13.5f, () -> colors.onSurface, true));
            TextView pkTv = makeText(item.pkg, 11f, () -> colors.onSurfaceMuted, false);
            pkTv.setSingleLine(true);
            pkTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            meta.addView(pkTv);
            top.addView(meta, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (item.locked) {
                item.selected = false;
                TextView lockBadge = infoChip("🛡 LOCKED", () -> colors.primaryContainer, () -> colors.onPrimaryContainer);
                top.addView(lockBadge);
            } else {
                Switch sw = new Switch(activity);
                RoxTheme.styleSwitch(sw);
                sw.setContentDescription(item.label);
                sw.setChecked(item.selected);
                sw.setOnCheckedChangeListener((btn, checked) -> {
                    item.selected = checked;
                    onToggle.run();
                });
                top.addView(sw);
            }
            card.addView(top);

            ChipFlowLayout chips = new ChipFlowLayout(activity, dp(6), dp(4));
            boolean isMed = "medium".equalsIgnoreCase(item.risk) || "med".equalsIgnoreCase(item.risk);
            chips.addView(infoChip(isMed ? "MED" : "LOW",
                    () -> isMed ? colors.warningBg : UiKit.Colors.applyAlpha(colors.green, 0x26),
                    () -> isMed ? colors.warningFg : colors.green));
            if (!item.reason.isEmpty()) {
                chips.addView(infoChip(item.reason, () -> colors.surfaceHigh, () -> colors.onSurfaceVariant));
            }
            LinearLayout.LayoutParams chLp = matchWrap();
            chLp.topMargin = dp(6);
            card.addView(chips, chLp);
            return card;
        }

        private void openAppPicker(String title, List<String> exclude, Consumer<String> onPicked) {
            if (!alive()) return;
            Set<String> excluded = new LinkedHashSet<>(exclude != null ? exclude : Collections.emptyList());
            List<UiApp> candidates = new ArrayList<>();
            if (lastSummary != null) {
                for (UiApp app : lastSummary.installedApps) {
                    if (!excluded.contains(app.pkg)) candidates.add(app);
                }
            }
            if (candidates.isEmpty()) {
                Toast.makeText(activity, "No additional apps available to pick.", Toast.LENGTH_SHORT).show();
                return;
            }
            Collections.sort(candidates, (a, b) -> a.label.compareToIgnoreCase(b.label));
            String[] labels = new String[candidates.size()];
            for (int i = 0; i < candidates.size(); i++) {
                UiApp app = candidates.get(i);
                String ab = AppPlaybookStore.badgeFor(activity, app.pkg);
                labels[i] = app.label + "  [" + ab + "]" + (app.isSystem ? " (system)" : "");
            }
            RoxTheme.alert(activity)
                    .setTitle(title)
                    .setItems(labels, (d, which) -> {
                        if (which >= 0 && which < candidates.size()) {
                            UiApp chosen = candidates.get(which);
                            if (currentPlan != null) {
                                currentPlan.appLabels.put(chosen.pkg, chosen.label);
                            }
                            onPicked.accept(chosen.pkg);
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }

        private void runExportProfile(TextView targetBanner) {
            if (currentPlan == null) return;
            try {
                host.exportProfile(clonePlan(currentPlan), res -> safeUi(() -> {
                    String msg = nonEmpty(res, "Profile exported.");
                    if (targetBanner != null) {
                        targetBanner.setText("✓ " + msg);
                        tint(targetBanner, () -> colors.green);
                        targetBanner.setVisibility(View.VISIBLE);
                        UiKit.jellyEnter(targetBanner, 0, 5f);
                    } else {
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                    }
                }));
            } catch (Exception e) {
                if (targetBanner != null) {
                    targetBanner.setText("Export failed: " + safe(e.getMessage()));
                    tint(targetBanner, () -> colors.error);
                    targetBanner.setVisibility(View.VISIBLE);
                }
            }
        }

        // ------------------------------------------------------------ Step 4: Applying & Done

        private View buildStep4Apply() {
            ScrollView sv = makeScroll();
            LinearLayout body = makeScrollBody();

            // Live status banner
            LinearLayout banner = new LinearLayout(activity);
            banner.setOrientation(LinearLayout.VERTICAL);
            backdrop(banner, () -> UiKit.outlined(activity,
                    colors.surfaceContainer, 22,
                    UiKit.Colors.applyAlpha(colors.primary, 0x66), 1.2f));
            banner.setPadding(dp(16), dp(14), dp(16), dp(14));

            LinearLayout bTop = new LinearLayout(activity);
            bTop.setOrientation(LinearLayout.HORIZONTAL);
            bTop.setGravity(Gravity.CENTER_VERTICAL);

            applyPulseDot = new StepDotPulseView(activity, () -> colors.primary);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(14), dp(14));
            dotLp.rightMargin = dp(10);
            bTop.addView(applyPulseDot, dotLp);

            applyBannerTitle = makeText("Applying to TV…", 16f, () -> colors.onSurface, true);
            bTop.addView(applyBannerTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            applyPercentTv = makeText("0%", 14f, () -> colors.primary, true);
            bTop.addView(applyPercentTv);
            banner.addView(bTop);

            applyBannerSub = makeText("Keeping a rollback snapshot so every change stays reversible.",
                    12.5f, () -> colors.onSurfaceVariant, false);
            applyBannerSub.setPadding(dp(24), dp(3), 0, dp(10));
            banner.addView(applyBannerSub);

            applyProgressBar = new AnimatedProgressBar(activity, colors);
            banner.addView(applyProgressBar, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));

            body.addView(banner, cardMargin(12));

            // Dynamic progress rows
            applyStepsCard = new LinearLayout(activity);
            applyStepsCard.setOrientation(LinearLayout.VERTICAL);
            rebuildStepRows(applyStepsCard, applyRows, APPLY_DEFAULT_LABELS, APPLY_DEFAULT_DETAILS);
            body.addView(applyStepsCard, cardMargin(12));

            // Joyful completion / error summary card
            applyResultCard = makeCard(22, () -> colors.surfaceContainer);
            applyResultCard.setVisibility(View.GONE);
            applyResultBadge = infoChip("✓ Complete", () -> UiKit.Colors.applyAlpha(colors.green, 0x2A), () -> colors.green);
            applyResultCard.addView(applyResultBadge, wrapWrap());

            applyResultTitle = makeText("TV Ready!", 22f, () -> colors.onSurface, true);
            applyResultTitle.setPadding(0, dp(10), 0, 0);
            applyResultCard.addView(applyResultTitle);

            applyResultMsg = makeText("", 13.5f, () -> colors.onSurfaceVariant, false);
            applyResultMsg.setPadding(0, dp(4), 0, 0);
            applyResultMsg.setLineSpacing(dp(2), 1.08f);
            applyResultCard.addView(applyResultMsg);

            applyResultHint = makeText("", 12.5f, () -> colors.warningFg, true);
            applyResultHint.setPadding(0, dp(8), 0, 0);
            applyResultHint.setVisibility(View.GONE);
            applyResultCard.addView(applyResultHint);

            applyResultChips = new ChipFlowLayout(activity, dp(6), dp(6));
            LinearLayout.LayoutParams rcLp = matchWrap();
            rcLp.topMargin = dp(12);
            applyResultCard.addView(applyResultChips, rcLp);
            body.addView(applyResultCard, cardMargin(12));

            // Post-apply actions card (Undo, Export, Launch Mode)
            applyActionsCard = makeCard(20, () -> colors.surfaceContainer);
            applyActionsCard.setVisibility(View.GONE);

            TextView modeLbl = makeText("Open Rox Controller in", 12.5f, () -> colors.onSurfaceVariant, true);
            modeLbl.setPadding(0, 0, 0, dp(6));
            applyActionsCard.addView(modeLbl);

            launchModeSeg = new SlidingSegView(activity,
                    new String[]{"Full Mode", "Simple Mode"},
                    colors.surfaceHighest, colors.primary,
                    colors.onPrimary, colors.onSurfaceVariant,
                    13.5f, 4f,
                    idx -> launchSimpleMode = (idx == 1));
            applyActionsCard.addView(launchModeSeg, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

            LinearLayout btnRow = new LinearLayout(activity);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setPadding(0, dp(12), 0, 0);

            applyUndoBtn = pillButton("Undo TV Changes", () -> colors.warningBg, () -> colors.warningFg, 12.5f, 12, 10);
            applyUndoBtn.setGravity(Gravity.CENTER);
            applyUndoBtn.setOnClickListener(v -> confirmAndRunUndo());
            btnRow.addView(applyUndoBtn, weightLp(0, 5));

            applyExportBtn = pillButton("Export Profile", () -> colors.secondaryContainer,
                    () -> colors.onSecondaryContainer, 12.5f, 12, 10);
            applyExportBtn.setGravity(Gravity.CENTER);
            applyExportBtn.setOnClickListener(v -> runExportProfile(applyToastTv));
            btnRow.addView(applyExportBtn, weightLp(5, 0));
            applyActionsCard.addView(btnRow);

            applyToastTv = makeText("", 12.5f, () -> colors.green, true);
            applyToastTv.setVisibility(View.GONE);
            applyToastTv.setPadding(dp(2), dp(8), dp(2), 0);
            applyActionsCard.addView(applyToastTv);

            body.addView(applyActionsCard, cardMargin(12));

            // Expandable log drawer
            applyLogDrawer = buildLogDrawer("Show Details");
            body.addView(applyLogDrawer.root, cardMargin(8));

            sv.addView(body);
            return sv;
        }

        private void beginApply() {
            if (applying) return;
            isUndoRun = false;
            final int token = ++applyToken;
            applying = true;
            applySucceeded = false;

            if (currentStep != 4) goToStep(4);

            applyResultCard.setVisibility(View.GONE);
            applyActionsCard.setVisibility(View.GONE);
            applyToastTv.setVisibility(View.GONE);
            applyLogDrawer.clear();
            rebuildStepRows(applyStepsCard, applyRows, APPLY_DEFAULT_LABELS, APPLY_DEFAULT_DETAILS);
            markStepActive(applyRows, 0, APPLY_DEFAULT_LABELS[0], APPLY_DEFAULT_DETAILS[0]);

            applyBannerTitle.setText("Applying plan to TV…");
            applyBannerSub.setText("Please keep your TV powered on for a few seconds.");
            applyPulseDot.setColor(() -> colors.primary);
            applyPulseDot.start();
            applyPercentTv.setText("4%");
            tint(applyPercentTv, () -> colors.primary);
            applyProgressBar.setCompleteState(false, false);
            applyProgressBar.setIndeterminate(true);
            applyProgressBar.setProgress(4, true);
            rebuildBottomBarForStep(4);

            final UiPlan approved = clonePlan(currentPlan != null ? currentPlan : new UiPlan());
            final ApplySink sink = makeApplySink(token, false);
            try {
                host.applyPlan(approved, sink);
            } catch (Exception e) {
                sink.onDone(false, safe(e.getMessage()), "Verify TV connection and tap Retry Apply.");
            }
        }

        private void confirmAndRunUndo() {
            if (!alive() || applying || provisioning) return;
            RoxTheme.alert(activity)
                    .setTitle("Undo TV Changes?")
                    .setMessage("This restores the TV's previous app states, DNS, and animation scale from the saved rollback snapshot.")
                    .setPositiveButton("Restore TV", (d, w) -> beginUndo())
                    .setNegativeButton("Cancel", null)
                    .show();
        }

        private void beginUndo() {
            if (applying) return;
            isUndoRun = true;
            final int token = ++applyToken;
            applying = true;
            applySucceeded = false;

            if (currentStep != 4) goToStep(4);
            updateHeader(4, true);

            applyResultCard.setVisibility(View.GONE);
            applyActionsCard.setVisibility(View.GONE);
            applyToastTv.setVisibility(View.GONE);
            applyLogDrawer.clear();
            String[] undoLabels = {"Loading rollback snapshot", "Restoring apps & settings", "Verifying TV health"};
            String[] undoDetails = {"Reading previous state", "Re-enabling disabled packages & DNS", "Confirming TV responsiveness"};
            rebuildStepRows(applyStepsCard, applyRows, undoLabels, undoDetails);
            markStepActive(applyRows, 0, undoLabels[0], undoDetails[0]);

            applyBannerTitle.setText("Restoring TV…");
            applyBannerSub.setText("Undoing previous setup optimizations.");
            applyPulseDot.setColor(() -> colors.warningFg);
            applyPulseDot.start();
            applyPercentTv.setText("10%");
            tint(applyPercentTv, () -> colors.warningFg);
            applyProgressBar.setCompleteState(false, false);
            applyProgressBar.setIndeterminate(true);
            applyProgressBar.setProgress(10, true);
            rebuildBottomBarForStep(4);

            final ApplySink sink = makeApplySink(token, true);
            try {
                host.undoLastChanges(sink);
            } catch (Exception e) {
                sink.onDone(false, safe(e.getMessage()), "Ensure TV is reachable over Wi-Fi and try again.");
            }
        }

        private ApplySink makeApplySink(int token, boolean undo) {
            return new ApplySink() {
                @Override
                public void onStep(int index, int total, String label, String detail, int percent) {
                    safeUi(() -> {
                        if (token != applyToken) return;
                        int pct = Math.max(0, Math.min(100, percent));
                        ensureRowCount(applyStepsCard, applyRows, Math.max(total, index + 1),
                                undo ? new String[]{"Restoring TV"} : APPLY_DEFAULT_LABELS,
                                undo ? new String[]{"Applying snapshot"} : APPLY_DEFAULT_DETAILS);
                        markStepActive(applyRows, index, label, detail);
                        applyBannerTitle.setText(nonEmpty(label, undo ? "Restoring TV…" : "Applying changes…"));
                        applyBannerSub.setText(nonEmpty(detail, "Communicating with TV"));
                        applyPercentTv.setText(pct + "%");
                        applyProgressBar.setIndeterminate(pct < 100);
                        applyProgressBar.setProgress(pct, true);
                    });
                }

                @Override
                public void onLog(String line) {
                    safeUi(() -> {
                        if (token != applyToken) return;
                        applyLogDrawer.append(line);
                    });
                }

                @Override
                public void onDone(boolean ok, String summary, String hint) {
                    safeUi(() -> {
                        if (token != applyToken) return;
                        applying = false;
                        applySucceeded = ok;
                        applyPulseDot.stop();
                        applyProgressBar.setIndeterminate(false);
                        applyResultCard.setVisibility(View.VISIBLE);
                        applyResultChips.removeAllViews();

                        if (ok) {
                            markAllDone(applyRows);
                            applyProgressBar.setCompleteState(true, false);
                            applyProgressBar.setProgress(100, true);
                            applyPercentTv.setText("100%");
                            tint(applyPercentTv, () -> colors.green);
                            applyPulseDot.setColor(() -> colors.green);
                            applyBannerTitle.setText(undo ? "TV Restored" : "All Set!");
                            applyBannerSub.setText(undo
                                    ? "Your previous TV configuration is back."
                                    : "Your personalized TV setup is live.");

                            applyResultBadge.setText(undo ? "↺ Restored" : "✓ Complete");
                            backdrop(applyResultBadge, () -> UiKit.shape(activity,
                                    UiKit.Colors.applyAlpha(colors.green, 0x2A), 99));
                            tint(applyResultBadge, () -> colors.green);
                            applyResultTitle.setText(undo ? "Changes Undone" : "TV Ready!");
                            applyResultMsg.setText(nonEmpty(summary, undo
                                    ? "Previous settings and app states have been restored."
                                    : "Rox Home launcher and your chosen settings are applied."));
                            applyResultHint.setVisibility(View.GONE);

                            if (!undo && currentPlan != null) {
                                String src = lastSummary != null && !lastSummary.artifactSource.isEmpty()
                                        ? lastSummary.artifactSource : "bundled";
                                applyResultChips.addView(infoChip("Source: " + src, () -> colors.surfaceHigh, () -> colors.onSurface));
                                applyResultChips.addView(infoChip(countSelectedDisables(currentPlan) + " apps disabled",
                                        () -> colors.surfaceHigh, () -> colors.onSurface));
                                applyResultChips.addView(infoChip(currentPlan.animScale + "x anims",
                                        () -> colors.surfaceHigh, () -> colors.onSurface));
                                if (currentPlan.enableAdBlockDns && !safe(currentPlan.privateDnsHost).isEmpty()) {
                                    applyResultChips.addView(infoChip("DNS: " + currentPlan.privateDnsHost,
                                            () -> colors.primaryContainer, () -> colors.onPrimaryContainer));
                                }
                            }

                            applyActionsCard.setVisibility(View.VISIBLE);
                            boolean canUndo = false;
                            try {
                                canUndo = host.hasExistingRollback();
                            } catch (Exception ignored) {
                            }
                            applyUndoBtn.setVisibility((canUndo || !undo) ? View.VISIBLE : View.GONE);
                            applyExportBtn.setVisibility(currentPlan != null ? View.VISIBLE : View.GONE);
                            UiKit.jellyEnter(applyResultCard, 0, 10f);
                            UiKit.jellyEnter(applyActionsCard, 70, 10f);
                        } else {
                            markActiveAsError(applyRows);
                            applyProgressBar.setCompleteState(false, true);
                            tint(applyPercentTv, () -> colors.error);
                            applyPulseDot.setColor(() -> colors.error);
                            applyBannerTitle.setText(undo ? "Undo hit a snag" : "Apply hit a snag");
                            applyBannerSub.setText("Review details below or retry safely.");

                            applyResultBadge.setText("Needs Attention");
                            backdrop(applyResultBadge, () -> UiKit.shape(activity, colors.errorContainer, 99));
                            tint(applyResultBadge, () -> colors.error);
                            applyResultTitle.setText(undo ? "Couldn't Restore Yet" : "Apply Paused");
                            applyResultMsg.setText(nonEmpty(summary, "Some steps didn't finish."));
                            String tip = nonEmpty(hint, "Make sure the TV stays awake on Wi-Fi, then tap Retry.");
                            applyResultHint.setText("Tip: " + tip);
                            applyResultHint.setVisibility(View.VISIBLE);
                            UiKit.jellyEnter(applyResultCard, 0, 8f);
                        }
                        rebuildBottomBarForStep(4);
                        if (ok && applyFinishBtn != null) {
                            UiKit.jellyPop(applyFinishBtn, 0.94f, 0.92f, 340);
                        }
                    });
                }
            };
        }

        // ------------------------------------------------------------ Bottom Action Bar

        private void rebuildBottomBarForStep(int step) {
            bottomBar.removeAllViews();
            switch (step) {
                case 0: {
                    TextView startBtn = primaryButton("Start Setup");
                    startBtn.setOnClickListener(v -> startSetupFromStep0());
                    bottomBar.addView(startBtn, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
                    break;
                }
                case 1: {
                    if (provisioning) {
                        provCancelBtn = secondaryButton("Cancel Setup");
                        provCancelBtn.setOnClickListener(v -> cancelRunningProvision());
                        bottomBar.addView(provCancelBtn, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));
                    } else if (lastSummary != null && lastSummary.ok) {
                        TextView backBtn = secondaryButton("Back");
                        backBtn.setOnClickListener(v -> goToStep(0));
                        bottomBar.addView(backBtn, new LinearLayout.LayoutParams(dp(96), dp(52)));

                        provNextBtn = primaryButton("Next: Personalize TV");
                        provNextBtn.setOnClickListener(v -> goToStep(2));
                        LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
                        nLp.leftMargin = dp(10);
                        bottomBar.addView(provNextBtn, nLp);
                    } else {
                        TextView backBtn = secondaryButton("Back");
                        backBtn.setOnClickListener(v -> goToStep(0));
                        bottomBar.addView(backBtn, new LinearLayout.LayoutParams(dp(96), dp(52)));

                        provRetryBtn = primaryButton("Retry Setup");
                        provRetryBtn.setOnClickListener(v -> beginProvision());
                        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
                        rLp.leftMargin = dp(10);
                        bottomBar.addView(provRetryBtn, rLp);
                    }
                    break;
                }
                case 2: {
                    TextView backBtn = secondaryButton("Back");
                    backBtn.setOnClickListener(v -> goToStep(lastSummary != null ? 1 : 0));
                    bottomBar.addView(backBtn, new LinearLayout.LayoutParams(dp(96), dp(52)));

                    generateBtn = primaryButton("Generate My TV Plan");
                    generateBtn.setOnClickListener(v -> triggerGeneratePlan(false));
                    LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
                    gLp.leftMargin = dp(10);
                    bottomBar.addView(generateBtn, gLp);
                    break;
                }
                case 3: {
                    TextView backBtn = secondaryButton("Back");
                    backBtn.setOnClickListener(v -> goToStep(2));
                    bottomBar.addView(backBtn, new LinearLayout.LayoutParams(dp(96), dp(52)));

                    TextView applyBtn = primaryButton("Apply to TV");
                    applyBtn.setOnClickListener(v -> beginApply());
                    LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
                    aLp.leftMargin = dp(10);
                    bottomBar.addView(applyBtn, aLp);
                    break;
                }
                case 4: {
                    if (applying) {
                        TextView busyBtn = secondaryButton("Working on TV…");
                        busyBtn.setEnabled(false);
                        busyBtn.setAlpha(0.6f);
                        bottomBar.addView(busyBtn, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));
                    } else if (applySucceeded) {
                        applyFinishBtn = primaryButton("Open Remote");
                        applyFinishBtn.setOnClickListener(v -> {
                            String ip = activeHost;
                            boolean simple = launchSimpleMode;
                            safeDismiss();
                            try {
                                host.onWizardFinished(ip, simple);
                            } catch (Exception ignored) {
                            }
                        });
                        bottomBar.addView(applyFinishBtn, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
                    } else {
                        applyBackBtn = secondaryButton(currentPlan != null ? "Review" : "Back");
                        applyBackBtn.setOnClickListener(v -> goToStep(currentPlan != null ? 3 : 0));
                        bottomBar.addView(applyBackBtn, new LinearLayout.LayoutParams(dp(110), dp(52)));

                        applyRetryBtn = primaryButton(isUndoRun ? "Retry Undo" : "Retry Apply");
                        applyRetryBtn.setOnClickListener(v -> {
                            if (isUndoRun) beginUndo();
                            else beginApply();
                        });
                        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
                        rLp.leftMargin = dp(10);
                        bottomBar.addView(applyRetryBtn, rLp);
                    }
                    break;
                }
            }
        }

        // ------------------------------------------------------------ Step Rows & Log Drawer

        private void rebuildStepRows(LinearLayout container, List<StepRowHolder> holders,
                                     String[] labels, String[] details) {
            container.removeAllViews();
            holders.clear();
            int n = Math.max(labels.length, details.length);
            for (int i = 0; i < n; i++) {
                float topR = i == 0 ? 20f : 6f;
                float botR = i == n - 1 ? 20f : 6f;
                StepRowHolder row = createStepRow(
                        i < labels.length ? labels[i] : ("Step " + (i + 1)),
                        i < details.length ? details[i] : "",
                        topR, botR);
                holders.add(row);
                LinearLayout.LayoutParams lp = matchWrap();
                if (i < n - 1) lp.bottomMargin = dp(3);
                container.addView(row.root, lp);
            }
        }

        private void ensureRowCount(LinearLayout container, List<StepRowHolder> holders,
                                    int count, String[] labels, String[] details) {
            while (holders.size() < count) {
                int i = holders.size();
                String lbl = i < labels.length ? labels[i] : ("Step " + (i + 1));
                String det = i < details.length ? details[i] : "";
                StepRowHolder row = createStepRow(lbl, det, 6f, 20f);
                if (i > 0) {
                    float prevTop = (i - 1 == 0) ? 20f : 6f;
                    backdrop(holders.get(i - 1).root, () -> UiKit.shapeRadii(activity, colors.surfaceContainer, prevTop, 6f));
                    LinearLayout.LayoutParams prevLp = (LinearLayout.LayoutParams) holders.get(i - 1).root.getLayoutParams();
                    if (prevLp != null) prevLp.bottomMargin = dp(3);
                }
                holders.add(row);
                container.addView(row.root, matchWrap());
            }
        }

        private StepRowHolder createStepRow(String title, String sub, float topR, float botR) {
            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.HORIZONTAL);
            root.setGravity(Gravity.CENTER_VERTICAL);
            backdrop(root, () -> UiKit.shapeRadii(activity, colors.surfaceContainer, topR, botR));
            root.setPadding(dp(14), dp(12), dp(14), dp(12));

            StepBadgeView badge = new StepBadgeView(activity, colors);
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(dp(22), dp(22));
            bLp.rightMargin = dp(12);
            root.addView(badge, bLp);

            LinearLayout meta = new LinearLayout(activity);
            meta.setOrientation(LinearLayout.VERTICAL);
            TextView t = makeText(title, 13.5f, () -> colors.onSurfaceVariant, true);
            TextView s = makeText(sub, 11.5f, () -> colors.onSurfaceMuted, false);
            s.setPadding(0, dp(1), 0, 0);
            meta.addView(t);
            meta.addView(s);
            root.addView(meta, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            return new StepRowHolder(root, badge, t, s);
        }

        private void markStepActive(List<StepRowHolder> rows, int activeIdx, String label, String detail) {
            for (int i = 0; i < rows.size(); i++) {
                StepRowHolder r = rows.get(i);
                if (i < activeIdx) {
                    r.badge.setState(StepBadgeView.DONE);
                    tint(r.title, () -> colors.onSurface);
                    tint(r.sub, () -> colors.onSurfaceVariant);
                } else if (i == activeIdx) {
                    r.badge.setState(StepBadgeView.ACTIVE);
                    tint(r.title, () -> colors.primary);
                    if (label != null && !label.trim().isEmpty()) r.title.setText(label.trim());
                    if (detail != null && !detail.trim().isEmpty()) r.sub.setText(detail.trim());
                    tint(r.sub, () -> colors.onSurfaceVariant);
                } else {
                    r.badge.setState(StepBadgeView.PENDING);
                    tint(r.title, () -> colors.onSurfaceVariant);
                    tint(r.sub, () -> colors.onSurfaceMuted);
                }
            }
        }

        private void markAllDone(List<StepRowHolder> rows) {
            for (StepRowHolder r : rows) {
                r.badge.setState(StepBadgeView.DONE);
                tint(r.title, () -> colors.onSurface);
                tint(r.sub, () -> colors.onSurfaceVariant);
            }
        }

        private void markActiveAsError(List<StepRowHolder> rows) {
            for (StepRowHolder r : rows) {
                if (r.badge.getState() == StepBadgeView.ACTIVE) {
                    r.badge.setState(StepBadgeView.ERROR);
                    tint(r.title, () -> colors.error);
                    return;
                }
            }
            if (!rows.isEmpty()) {
                StepRowHolder last = rows.get(rows.size() - 1);
                last.badge.setState(StepBadgeView.ERROR);
                tint(last.title, () -> colors.error);
            }
        }

        private LogDrawerHolder buildLogDrawer(String closedLabel) {
            LinearLayout card = makeCard(18, () -> colors.surfaceLow);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));

            LinearLayout header = new LinearLayout(activity);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);

            TextView toggleTv = makeText(closedLabel + "  ▾", 12.5f, () -> colors.onSurfaceVariant, true);
            header.addView(toggleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView countTv = makeText("0 lines", 11.5f, () -> colors.onSurfaceMuted, false);
            header.addView(countTv);

            TextView copyBtn = pillButton("Copy", () -> colors.surfaceHigh, () -> colors.onSurfaceVariant, 11f, 10, 4);
            copyBtn.setVisibility(View.GONE);
            LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cpLp.leftMargin = dp(8);
            header.addView(copyBtn, cpLp);

            card.addView(header);

            ScrollView scroll = new ScrollView(activity);
            scroll.setVisibility(View.GONE);
            backdrop(scroll, () -> UiKit.shape(activity, colors.surface, 12));
            scroll.setPadding(dp(10), dp(8), dp(10), dp(8));

            TextView logTv = new TextView(activity);
            logTv.setTypeface(Typeface.MONOSPACE);
            logTv.setTextSize(11f);
            tint(logTv, () -> colors.onSurfaceVariant);
            logTv.setTextIsSelectable(true);
            logTv.setLineSpacing(dp(2), 1.05f);
            scroll.addView(logTv, matchWrap());

            LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(180));
            scLp.topMargin = dp(8);
            card.addView(scroll, scLp);

            final LogDrawerHolder holder = new LogDrawerHolder(card, toggleTv, countTv, copyBtn, scroll, logTv, closedLabel);
            header.setMinimumHeight(dp(48));
            header.setOnClickListener(v -> holder.toggle());
            copyBtn.setOnClickListener(v -> {
                String text = DiagnosticRedactor.redact(holder.fullText());
                PhoneDiagnostics.preview(activity, "Copy setup log", "Redacted details", text, null)
                        .setPositiveButton("Copy", (d, w) -> DiagnosticShare.copy(activity, "Rox Setup Log", text))
                        .show();
            });
            return holder;
        }

        // ------------------------------------------------------------ Data Helpers

        private UiPlan normalizePlan(UiPlan raw) {
            UiPlan p = raw != null ? raw : new UiPlan();
            if (p.source == null || p.source.trim().isEmpty()) p.source = "heuristic";
            if (p.summary == null) p.summary = "";
            if (p.greetingName == null) p.greetingName = safe(prefs.greetingName);
            p.columns = Math.max(3, Math.min(6, p.columns <= 0 ? prefs.columns : p.columns));
            p.dockColumns = Math.max(4, Math.min(8, p.dockColumns <= 0 ? 5 : p.dockColumns));
            p.wallpaperSeconds = Math.max(10, Math.min(300, p.wallpaperSeconds <= 0 ? prefs.wallpaperSeconds : p.wallpaperSeconds));
            if (p.dockPackages == null) p.dockPackages = new ArrayList<>();
            if (p.hiddenPackages == null) p.hiddenPackages = new ArrayList<>();
            if (p.disableItems == null) p.disableItems = new ArrayList<>();
            if (p.rejectedNotes == null) p.rejectedNotes = new ArrayList<>();
            if (p.appLabels == null) p.appLabels = new LinkedHashMap<>();
            p.privateDnsHost = p.enableAdBlockDns ? allowlistedDns(p.privateDnsHost) : "";
            return p;
        }

        private UiPlan clonePlan(UiPlan src) {
            UiPlan copy = new UiPlan();
            copy.source = src.source;
            copy.summary = src.summary;
            copy.greetingName = src.greetingName;
            copy.columns = src.columns;
            copy.dockColumns = src.dockColumns;
            copy.dockPackages = new ArrayList<>(src.dockPackages != null ? src.dockPackages : Collections.emptyList());
            copy.hiddenPackages = new ArrayList<>(src.hiddenPackages != null ? src.hiddenPackages : Collections.emptyList());
            copy.showRecentlyWatched = src.showRecentlyWatched;
            copy.useWallpaper = src.useWallpaper;
            copy.wallpaperSeconds = src.wallpaperSeconds;
            copy.animScale = src.animScale;
            copy.trimCaches = src.trimCaches;
            copy.enableAdBlockDns = src.enableAdBlockDns;
            copy.privateDnsHost = src.enableAdBlockDns ? allowlistedDns(src.privateDnsHost) : "";
            copy.setDefaultHome = src.setDefaultHome;
            copy.quickHdmiInput = src.quickHdmiInput;
            copy.quickHdmiName = src.quickHdmiName;
            copy.voiceLang = src.voiceLang;
            copy.installMrowser = src.installMrowser;
            copy.installKodi = src.installKodi;
            copy.mrowserAlreadyInstalled = src.mrowserAlreadyInstalled;
            copy.kodiAlreadyInstalled = src.kodiAlreadyInstalled;
            copy.storageFreeMb = src.storageFreeMb;
            copy.lowStorageForKodi = src.lowStorageForKodi;
            if (src.disableItems != null) {
                for (UiDisableItem it : src.disableItems) {
                    copy.disableItems.add(new UiDisableItem(it.pkg, it.label, it.reason, it.risk, it.selected, it.locked));
                }
            }
            copy.rejectedNotes = new ArrayList<>(src.rejectedNotes != null ? src.rejectedNotes : Collections.emptyList());
            if (src.appLabels != null) copy.appLabels.putAll(src.appLabels);
            return copy;
        }

        private PrefsInput clonePrefs(PrefsInput src) {
            PrefsInput p = new PrefsInput();
            p.preset = src.preset;
            p.greetingName = src.greetingName;
            p.voiceLang = src.voiceLang;
            p.columns = src.columns;
            p.useWallpaper = src.useWallpaper;
            p.wallpaperSeconds = src.wallpaperSeconds;
            p.showRecentlyWatched = src.showRecentlyWatched;
            p.optimizeDebloat = src.optimizeDebloat;
            p.adBlockDns = src.adBlockDns;
            p.dnsHost = allowlistedDns(src.dnsHost);
            p.setDefaultHome = src.setDefaultHome;
            p.quickHdmiInput = src.quickHdmiInput;
            p.quickHdmiName = src.quickHdmiName;
            p.aiProvider = src.aiProvider;
            p.aiKey = src.aiKey;
            p.aiModel = src.aiModel;
            p.aiLocalUrl = src.aiLocalUrl;
            p.skipAi = src.skipAi;
            return p;
        }

        private String allowlistedDns(String raw) {
            String s = safe(raw).trim().toLowerCase(Locale.US);
            if (DNS_ADGUARD_FAMILY.equals(s)) return DNS_ADGUARD_FAMILY;
            if (DNS_CLOUDFLARE.equals(s)) return DNS_CLOUDFLARE;
            return DNS_ADGUARD;
        }

        private String resolveLabel(UiPlan plan, String pkg) {
            if (plan != null && plan.appLabels != null) {
                String lbl = plan.appLabels.get(pkg);
                if (lbl != null && !lbl.trim().isEmpty()) return lbl.trim();
            }
            if (lastSummary != null) {
                for (UiApp app : lastSummary.installedApps) {
                    if (app.pkg.equals(pkg)) return app.label;
                }
            }
            int dot = pkg.lastIndexOf('.');
            if (dot >= 0 && dot < pkg.length() - 1) {
                String tail = pkg.substring(dot + 1);
                return Character.toUpperCase(tail.charAt(0)) + tail.substring(1);
            }
            return pkg;
        }

        private int countSelectedDisables(UiPlan plan) {
            int count = 0;
            if (plan != null && plan.disableItems != null) {
                for (UiDisableItem it : plan.disableItems) {
                    if (!it.locked && it.selected) count++;
                }
            }
            return count;
        }

        private String formatAiSource(String source) {
            String s = safe(source).trim();
            if (s.regionMatches(true, 0, "ai:", 0, 3)) {
                return "AI: " + s.substring(3).trim();
            }
            return s;
        }

        // ------------------------------------------------------------ UI Factory Helpers

        private int dp(float v) {
            return UiKit.dp(activity, v);
        }

        private ScrollView makeScroll() {
            ScrollView sv = new ScrollView(activity);
            sv.setFillViewport(true);
            sv.setVerticalScrollBarEnabled(false);
            return sv;
        }

        private LinearLayout makeScrollBody() {
            LinearLayout ll = new LinearLayout(activity);
            ll.setOrientation(LinearLayout.VERTICAL);
            ll.setPadding(0, dp(4), 0, dp(18));
            return ll;
        }

        private LinearLayout makeCard(float radiusDp, IntSupplier fill) {
            LinearLayout ll = new LinearLayout(activity);
            ll.setOrientation(LinearLayout.VERTICAL);
            backdrop(ll, () -> UiKit.shape(activity, fill.getAsInt(), colors.glass ? 22 : radiusDp));
            ll.setPadding(dp(15), dp(14), dp(15), dp(14));
            return ll;
        }

        private TextView makeText(String text, float sp, IntSupplier color, boolean bold) {
            TextView tv = new TextView(activity);
            tv.setText(text);
            tv.setTextSize(sp);
            tint(tv, color);
            tv.setTypeface(bold ? UiKit.sansBold() : UiKit.sansMedium());
            return tv;
        }

        private TextView sectionLabel(String text) {
            TextView tv = makeText(text, 12.5f, () -> colors.onSurfaceVariant, true);
            tv.setPadding(dp(2), 0, 0, dp(6));
            return tv;
        }

        private EditText makeInput(String hint, int inputType) {
            EditText et = new EditText(activity);
            et.setHint(hint);
            et.setHintTextColor(colors.onSurfaceMuted);
            tint(et, () -> colors.onSurface);
            et.setTextSize(14f);
            et.setTypeface(UiKit.sansMedium());
            et.setSingleLine(true);
            et.setInputType(inputType);
            backdrop(et, () -> UiKit.outlined(activity, colors.surfaceLow, 14, colors.outlineVariant, 1f));
            et.setPadding(dp(14), dp(8), dp(14), dp(8));
            return et;
        }

        private TextView primaryButton(String text) {
            TextView tv = makeText(text, 14.5f, () -> colors.onPrimary, true);
            tv.setGravity(Gravity.CENTER);
            backdrop(tv, () -> UiKit.shape(activity, colors.primary, 26));
            tv.setPadding(dp(18), dp(10), dp(18), dp(10));
            UiKit.attachExpressivePress(tv);
            return tv;
        }

        private TextView secondaryButton(String text) {
            TextView tv = makeText(text, 13.5f, () -> colors.onSurface, true);
            tv.setGravity(Gravity.CENTER);
            backdrop(tv, () -> UiKit.outlined(activity, colors.surfaceHigh, 26,
                    UiKit.Colors.applyAlpha(colors.outlineVariant, 0x80), 1f));
            tv.setPadding(dp(14), dp(10), dp(14), dp(10));
            UiKit.attachExpressivePress(tv);
            return tv;
        }

        private TextView pillButton(String text, IntSupplier bg, IntSupplier fg, float sp, float padH, float padV) {
            TextView tv = makeText(text, sp, fg, true);
            tv.setMinHeight(dp(48));
            tv.setMinWidth(dp(48));
            tv.setGravity(Gravity.CENTER);
            backdrop(tv, () -> UiKit.shape(activity, bg.getAsInt(), 99));
            tv.setPadding(dp(padH), dp(padV), dp(padH), dp(padV));
            UiKit.attachExpressivePress(tv);
            return tv;
        }

        private TextView selectableChip(String text) {
            TextView tv = makeText(text, 12.5f, () -> colors.onSurfaceVariant, true);
            tv.setMinHeight(dp(48));
            tv.setMinWidth(dp(48));
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(13), dp(8), dp(13), dp(8));
            backdrop(tv, () -> UiKit.outlined(activity, colors.surfaceLow, 99, colors.outlineVariant, 1f));
            UiKit.attachExpressivePress(tv);
            return tv;
        }

        private void updateChipGroup(Map<String, TextView> map, String activeKey) {
            for (Map.Entry<String, TextView> e : map.entrySet()) {
                boolean active = e.getKey().equals(activeKey);
                TextView tv = e.getValue();
                backdrop(tv, () -> active
                        ? UiKit.outlined(activity, colors.primaryContainer, 99, colors.primary, 1.3f)
                        : UiKit.outlined(activity, colors.surfaceLow, 99, colors.outlineVariant, 1f));
                tint(tv, () -> active ? colors.onPrimaryContainer : colors.onSurfaceVariant);
            }
        }

        private TextView infoChip(String text, IntSupplier bg, IntSupplier fg) {
            TextView tv = makeText(text, 11.5f, fg, true);
            backdrop(tv, () -> UiKit.shape(activity, bg.getAsInt(), 99));
            tv.setPadding(dp(10), dp(5), dp(10), dp(5));
            return tv;
        }

        private TextView miniActionBtn(String glyph, boolean enabled) {
            TextView tv = makeText(glyph, 12.5f, () -> enabled ? colors.onSurface : colors.onSurfaceMuted, true);
            tv.setGravity(Gravity.CENTER);
            backdrop(tv, () -> UiKit.shape(activity, colors.surfaceHigh, 10));
            tv.setEnabled(enabled);
            tv.setAlpha(enabled ? 1f : 0.4f);
            UiKit.attachExpressivePress(tv);
            return tv;
        }

        private LinearLayout.LayoutParams miniLp() {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
            lp.leftMargin = dp(4);
            return lp;
        }

        private Switch makeSwitchRow(LinearLayout parent, String title, String sub,
                                     boolean initial, Consumer<Boolean> onChange) {
            return makeSwitchRowWithSub(parent, title, sub, initial, onChange, null);
        }

        private Switch makeSwitchRowWithSub(LinearLayout parent, String title, String sub,
                                            boolean initial, Consumer<Boolean> onChange,
                                            TextView[] subOut) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(12), 0, dp(2));

            LinearLayout meta = new LinearLayout(activity);
            meta.setOrientation(LinearLayout.VERTICAL);
            meta.addView(makeText(title, 13.5f, () -> colors.onSurface, true));
            TextView subTv = makeText(sub, 11.5f, () -> colors.onSurfaceVariant, false);
            subTv.setPadding(0, dp(1), dp(8), 0);
            meta.addView(subTv);
            if (subOut != null && subOut.length > 0) subOut[0] = subTv;

            row.addView(meta, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Switch sw = new Switch(activity);
            RoxTheme.styleSwitch(sw);
            sw.setContentDescription(title);
            sw.setChecked(initial);
            sw.setOnCheckedChangeListener((v, checked) -> {
                if (onChange != null) onChange.accept(checked);
            });
            row.addView(sw);
            row.setOnClickListener(v -> sw.performClick());
            parent.addView(row);
            return sw;
        }

        private LinearLayout.LayoutParams matchWrap() {
            return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        private LinearLayout.LayoutParams wrapWrap() {
            return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        private LinearLayout.LayoutParams cardMargin(float bottomDp) {
            LinearLayout.LayoutParams lp = matchWrap();
            lp.bottomMargin = dp(bottomDp);
            return lp;
        }

        private LinearLayout.LayoutParams itemSpacing(float bottomDp) {
            LinearLayout.LayoutParams lp = matchWrap();
            lp.bottomMargin = dp(bottomDp);
            return lp;
        }

        private LinearLayout.LayoutParams weightLp(float leftDp, float rightDp) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = dp(leftDp);
            lp.rightMargin = dp(rightDp);
            return lp;
        }

        private String safe(String s) {
            return s == null ? "" : s;
        }

        private String nonEmpty(String s, String fallback) {
            return (s == null || s.trim().isEmpty()) ? fallback : s.trim();
        }

        private String safeText(EditText et) {
            return (et == null || et.getText() == null) ? "" : et.getText().toString().trim();
        }
    }

    // ------------------------------------------------------------ Small UI Holders

    private static final class StepRowHolder {
        final LinearLayout root;
        final StepBadgeView badge;
        final TextView title;
        final TextView sub;

        StepRowHolder(LinearLayout root, StepBadgeView badge, TextView title, TextView sub) {
            this.root = root;
            this.badge = badge;
            this.title = title;
            this.sub = sub;
        }
    }

    private static final class LogDrawerHolder {
        final LinearLayout root;
        final TextView toggleTv;
        final TextView countTv;
        final TextView copyBtn;
        final ScrollView scroll;
        final TextView logTv;
        final String closedLabel;
        final List<String> lines = new ArrayList<>();
        boolean expanded;

        LogDrawerHolder(LinearLayout root, TextView toggleTv, TextView countTv, TextView copyBtn,
                        ScrollView scroll, TextView logTv, String closedLabel) {
            this.root = root;
            this.toggleTv = toggleTv;
            this.countTv = countTv;
            this.copyBtn = copyBtn;
            this.scroll = scroll;
            this.logTv = logTv;
            this.closedLabel = closedLabel;
        }

        void toggle() {
            expanded = !expanded;
            scroll.setVisibility(expanded ? View.VISIBLE : View.GONE);
            copyBtn.setVisibility(expanded && !lines.isEmpty() ? View.VISIBLE : View.GONE);
            toggleTv.setText(expanded ? "Hide Details  ▴" : (closedLabel + "  ▾"));
            if (expanded) {
                UiKit.jellyEnter(scroll, 0, 5f);
                scrollToBottom();
            }
        }

        void clear() {
            lines.clear();
            logTv.setText("");
            countTv.setText("0 lines");
            copyBtn.setVisibility(View.GONE);
        }

        void append(String line) {
            if (line == null) return;
            String clean = line.trim();
            if (clean.isEmpty()) return;
            if (lines.size() >= MAX_LOG_LINES) lines.remove(0);
            lines.add(clean);
            logTv.setText(fullText());
            countTv.setText(lines.size() + (lines.size() == 1 ? " line" : " lines"));
            if (expanded) {
                copyBtn.setVisibility(View.VISIBLE);
                scrollToBottom();
            }
        }

        String fullText() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0) sb.append('\n');
                sb.append(lines.get(i));
            }
            return sb.toString();
        }

        private void scrollToBottom() {
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    // ------------------------------------------------------------ Custom Expressive Views

    private static class PaletteView extends View {
        UiKit.Colors colors;

        PaletteView(Context context, UiKit.Colors colors) {
            super(context);
            this.colors = colors;
        }
    }

    /** Animated 5-step pill indicator where the active dot smoothly elongates via ValueAnimator. */
    private static final class StepDotsView extends PaletteView {
        private final int count;
        private final float dp;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float animIndex;
        private int activeIdx;
        private ValueAnimator anim;

        StepDotsView(Context c, int count, UiKit.Colors colors) {
            super(c, colors);
            this.count = count;
            this.dp = c.getResources().getDisplayMetrics().density;
        }

        void setActive(int idx, boolean animate) {
            activeIdx = Math.max(0, Math.min(count - 1, idx));
            cancel();
            if (!animate || UiKit.motionReduced(getContext())) {
                animIndex = activeIdx;
                invalidate();
                return;
            }
            final float start = animIndex;
            anim = ValueAnimator.ofFloat(start, activeIdx);
            anim.setDuration(360);
            anim.setInterpolator(new UiKit.JellyInterpolator(5.2f, 10.5f));
            anim.addUpdateListener(a -> {
                animIndex = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }

        void cancel() {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
        }

        @Override
        protected void onDraw(Canvas cv) {
            float h = getHeight();
            if (h <= 0 || count <= 0) return;
            float dotD = Math.min(h, 8f * dp);
            float activeW = 26f * dp;
            float gap = 6f * dp;
            float cy = h / 2f;
            float x = 0f;
            for (int i = 0; i < count; i++) {
                float closeness = Math.max(0f, 1f - Math.abs(animIndex - i));
                float w = dotD + (activeW - dotD) * closeness;
                int col = closeness > 0.5f ? colors.primary : (i < activeIdx ? colors.green : colors.outlineVariant);
                paint.setColor(col);
                rect.set(x, cy - dotD / 2f, x + w, cy + dotD / 2f);
                cv.drawRoundRect(rect, dotD / 2f, dotD / 2f, paint);
                x += w + gap;
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            cancel();
        }
    }

    /** Smooth determinate + subtle sweeping indeterminate progress bar. */
    private static final class AnimatedProgressBar extends PaletteView {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float progress;
        private boolean completeOk;
        private boolean errorState;
        private boolean indeterminate;
        private float sweep;
        private ValueAnimator fillAnim;
        private ValueAnimator sweepAnim;

        AnimatedProgressBar(Context c, UiKit.Colors colors) {
            super(c, colors);
        }

        void setProgress(int targetPercent, boolean animate) {
            float target = Math.max(0f, Math.min(1f, targetPercent / 100f));
            if (fillAnim != null) fillAnim.cancel();
            if (!animate || UiKit.motionReduced(getContext())) {
                progress = target;
                invalidate();
                return;
            }
            fillAnim = ValueAnimator.ofFloat(progress, target);
            fillAnim.setDuration(420);
            fillAnim.setInterpolator(new DecelerateInterpolator(2.2f));
            fillAnim.addUpdateListener(a -> {
                progress = (float) a.getAnimatedValue();
                invalidate();
            });
            fillAnim.start();
        }

        void setCompleteState(boolean ok, boolean err) {
            completeOk = ok;
            errorState = err;
            invalidate();
        }

        void setIndeterminate(boolean enabled) {
            indeterminate = enabled && !UiKit.motionReduced(getContext());
            if (indeterminate) {
                if (sweepAnim == null || !sweepAnim.isRunning()) {
                    sweepAnim = ValueAnimator.ofFloat(-0.3f, 1.3f);
                    sweepAnim.setDuration(1400);
                    sweepAnim.setRepeatCount(ValueAnimator.INFINITE);
                    sweepAnim.setInterpolator(new LinearInterpolator());
                    sweepAnim.addUpdateListener(a -> {
                        sweep = (float) a.getAnimatedValue();
                        invalidate();
                    });
                    sweepAnim.start();
                }
            } else {
                if (sweepAnim != null) {
                    sweepAnim.cancel();
                    sweepAnim = null;
                }
            }
            invalidate();
        }

        void cancel() {
            if (fillAnim != null) {
                fillAnim.cancel();
                fillAnim = null;
            }
            if (sweepAnim != null) {
                sweepAnim.cancel();
                sweepAnim = null;
            }
        }

        @Override
        protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = h / 2f;
            paint.setColor(colors.surfaceHighest);
            rect.set(0, 0, w, h);
            cv.drawRoundRect(rect, r, r, paint);

            int baseFill = errorState ? colors.error : (completeOk ? colors.green : colors.primary);
            float fillW = Math.max(progress > 0f ? h : 0f, w * progress);
            if (fillW > 0f) {
                paint.setColor(baseFill);
                rect.set(0, 0, Math.min(w, fillW), h);
                cv.drawRoundRect(rect, r, r, paint);
            }
            if (indeterminate && !errorState && !completeOk) {
                float bandW = w * 0.24f;
                float left = Math.max(0f, sweep * w - bandW / 2f);
                float right = Math.min(w, left + bandW);
                if (right > left) {
                    paint.setColor(UiKit.Colors.applyAlpha(colors.onPrimary, 0x55));
                    rect.set(left, 0, right, h);
                    cv.drawRoundRect(rect, r, r, paint);
                }
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            cancel();
        }
    }

    /** Small pulsing status indicator dot for live banners. */
    private static final class StepDotPulseView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private IntSupplier color;
        private float phase;
        private ValueAnimator anim;

        StepDotPulseView(Context c, IntSupplier color) {
            super(c);
            this.color = color;
        }

        void setColor(IntSupplier color) {
            this.color = color;
            invalidate();
        }

        void start() {
            stop();
            if (UiKit.motionReduced(getContext())) return;
            anim = ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(1100);
            anim.setRepeatCount(ValueAnimator.INFINITE);
            anim.setRepeatMode(ValueAnimator.REVERSE);
            anim.addUpdateListener(a -> {
                phase = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }

        void stop() {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            phase = 0f;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas cv) {
            float s = Math.min(getWidth(), getHeight());
            if (s <= 0) return;
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            paint.setColor(UiKit.Colors.applyAlpha(color.getAsInt(), Math.round(90 * (1f - phase))));
            cv.drawCircle(cx, cy, s * (0.34f + 0.16f * phase), paint);
            paint.setColor(color.getAsInt());
            cv.drawCircle(cx, cy, s * 0.28f, paint);
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            stop();
        }
    }

    /** Step row icon badge: pending dot -> active ring -> green checkmark -> red alert badge. */
    private static final class StepBadgeView extends PaletteView {
        static final int PENDING = 0;
        static final int ACTIVE = 1;
        static final int DONE = 2;
        static final int ERROR = 3;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path checkPath = new Path();
        private int state = PENDING;

        StepBadgeView(Context c, UiKit.Colors colors) {
            super(c, colors);
        }

        int getState() {
            return state;
        }

        void setState(int newState) {
            if (state == newState) return;
            state = newState;
            invalidate();
            if (newState == DONE || newState == ERROR) {
                UiKit.jellyPop(this, 0.85f, 0.85f, 280);
            }
        }

        @Override
        protected void onDraw(Canvas cv) {
            float s = Math.min(getWidth(), getHeight());
            if (s <= 0) return;
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = s * 0.42f;
            if (state == PENDING) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(2f, s * 0.085f));
                paint.setColor(colors.outlineVariant);
                cv.drawCircle(cx, cy, r * 0.78f, paint);
            } else if (state == ACTIVE) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(UiKit.Colors.applyAlpha(colors.primary, 0x33));
                cv.drawCircle(cx, cy, r, paint);
                paint.setColor(colors.primary);
                cv.drawCircle(cx, cy, r * 0.48f, paint);
            } else if (state == DONE) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(UiKit.Colors.applyAlpha(colors.green, 0x30));
                cv.drawCircle(cx, cy, r, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(2.2f, s * 0.11f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setColor(colors.green);
                checkPath.reset();
                checkPath.moveTo(cx - r * 0.42f, cy + r * 0.02f);
                checkPath.lineTo(cx - r * 0.12f, cy + r * 0.34f);
                checkPath.lineTo(cx + r * 0.45f, cy - r * 0.30f);
                cv.drawPath(checkPath, paint);
            } else {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(UiKit.Colors.applyAlpha(colors.error, 0x33));
                cv.drawCircle(cx, cy, r, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(2.2f, s * 0.11f));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setColor(colors.error);
                cv.drawLine(cx, cy - r * 0.4f, cx, cy + r * 0.08f, paint);
                paint.setStyle(Paint.Style.FILL);
                cv.drawCircle(cx, cy + r * 0.38f, Math.max(1.8f, s * 0.07f), paint);
            }
        }
    }

    /** Crisp spinning arc ring for the Step 2 AI thinking overlay. */
    private static final class ProgressRingView extends PaletteView {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private float angle;
        private ValueAnimator anim;

        ProgressRingView(Context c, UiKit.Colors colors) {
            super(c, colors);
            track.setStyle(Paint.Style.STROKE);
            arc.setStyle(Paint.Style.STROKE);
            arc.setStrokeCap(Paint.Cap.ROUND);
        }

        void start() {
            stop();
            if (UiKit.motionReduced(getContext())) return;
            anim = ValueAnimator.ofFloat(0f, 360f);
            anim.setDuration(920);
            anim.setRepeatCount(ValueAnimator.INFINITE);
            anim.setInterpolator(new LinearInterpolator());
            anim.addUpdateListener(a -> {
                angle = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }

        void stop() {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
        }

        @Override
        protected void onDraw(Canvas cv) {
            track.setColor(colors.surfaceHighest);
            arc.setColor(colors.primary);
            float s = Math.min(getWidth(), getHeight());
            if (s <= 0) return;
            float stroke = Math.max(4f, s * 0.1f);
            track.setStrokeWidth(stroke);
            arc.setStrokeWidth(stroke);
            float pad = stroke / 2f + 2f;
            oval.set(pad, pad, getWidth() - pad, getHeight() - pad);
            cv.drawArc(oval, 0, 360, false, track);
            cv.drawArc(oval, angle - 90f, 105f, false, arc);
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            stop();
        }
    }

    /** Lightweight wrapping chip row (zero external dependencies). */
    private static final class ChipFlowLayout extends ViewGroup {
        private final int hGap;
        private final int vGap;

        ChipFlowLayout(Context c, int hGapPx, int vGapPx) {
            super(c);
            this.hGap = hGapPx;
            this.vGap = vGapPx;
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int maxWidth = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
                    ? Integer.MAX_VALUE : MeasureSpec.getSize(widthSpec);
            int padH = getPaddingLeft() + getPaddingRight();
            int avail = Math.max(0, maxWidth - padH);

            int x = 0;
            int y = getPaddingTop();
            int lineH = 0;
            int maxLineW = 0;
            int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                measureChild(child, widthSpec, heightSpec);
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();
                if (x > 0 && x + cw > avail) {
                    maxLineW = Math.max(maxLineW, x - hGap);
                    x = 0;
                    y += lineH + vGap;
                    lineH = 0;
                }
                x += cw + hGap;
                lineH = Math.max(lineH, ch);
            }
            if (x > 0) maxLineW = Math.max(maxLineW, x - hGap);
            int desiredW = maxLineW + padH;
            int desiredH = y + lineH + getPaddingBottom();
            setMeasuredDimension(resolveSize(desiredW, widthSpec), resolveSize(desiredH, heightSpec));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int avail = Math.max(0, (r - l) - getPaddingLeft() - getPaddingRight());
            int x = getPaddingLeft();
            int y = getPaddingTop();
            int lineH = 0;
            int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();
                if (x > getPaddingLeft() && x - getPaddingLeft() + cw > avail) {
                    x = getPaddingLeft();
                    y += lineH + vGap;
                    lineH = 0;
                }
                child.layout(x, y, x + cw, y + ch);
                x += cw + hGap;
                lineH = Math.max(lineH, ch);
            }
        }
    }
}
