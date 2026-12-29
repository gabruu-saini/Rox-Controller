package com.rox.controller;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Matrix;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.graphics.drawable.LayerDrawable;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Material 3 Expressive + Dynamic Color Android TV Remote for Rox Controller.
 * Designed around real tonal elevation, connected button groups, proper edge-to-edge insets,
 * customizable HDMI quick toggle, Gemini/Google Assistant routines, and home-screen pinning.
 */
public final class MainActivity extends Activity {
    private static final int REQ_ADD_PHOTOS = 101;
    private static final int REQ_REPLACE_PHOTO = 102;
    private static final int REQ_VOICE_INPUT = 103;
    private static final int REQ_VOICE_CHANNEL = 104;
    private static final int REQ_VOICE_AI = 105;
    private static final int REQ_PERM_AUDIO = 201;
    private static final int REQ_PERM_CAMERA = 202;
    private java.util.function.Consumer<Boolean> pendingQrCallback;
    private static final String DEFAULT_TV_IP = "192.168.1.6";

    private static final String TAB_REMOTE = "remote";
    private static final String TAB_APPS = "apps";
    private static final String TAB_PHOTOS = "photos";
    private static final String TAB_MORE = "more";

    private SharedPreferences prefs;
    private TvApi api;
    private PhoneDiagnostics diagnostics;
    private TvDisplayControls tvDisplay;
    private boolean qrPairing;
    private UiKit.Colors colors;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService netPool = Executors.newFixedThreadPool(4);
    private final ExecutorService fastPool = Executors.newSingleThreadExecutor();
    private volatile boolean destroyed;

    private void safeNetExec(Runnable task) {
        if (destroyed || netPool.isShutdown()) return;
        try {
            netPool.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void safeFastExec(Runnable task) {
        if (destroyed || fastPool.isShutdown()) return;
        try {
            fastPool.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }
    private final LruCache<String, Bitmap> bannerCache = new LruCache<>(40);

    private boolean hapticsEnabled = true;
    private boolean simpleMode = false;
    private boolean suppressSimpleSwitch = false;
    private int padMode = 0; // 0 = trackpad, 1 = dpad, 2 = mouse
    private String currentTab = TAB_REMOTE;
    private long photoVersion = System.currentTimeMillis();
    private String replaceTargetId;
    private String cctvRawInputName = "CCTV Viewer (NVR)";
    private String quickInputLabel = "CCTV";
    private String quickInputName = "CCTV Viewer (NVR)";
    private String quickInputIcon = UiKit.IconView.CCTV;
    private UiKit.IconView quickToggleIconView;
    private TextView quickToggleLabelView;
    private UiKit.IconView simpleQuickIconView;
    private TextView simpleQuickLabelView;
    private TextView quickToggleSummaryView;

    private static final class KeyJob {
        String key;
        int n;
        String text;
        KeyJob(String k, int n) { this.key = k; this.n = n; }
        KeyJob(String text) { this.key = "text"; this.text = text; }
    }
    private final Deque<KeyJob> keyQueue = new ArrayDeque<>();
    private boolean pumping;
    private boolean pairingBusy;
    private boolean remoteReady;

    // Coalesced low-latency mouse state
    private int pendingDx, pendingDy, pendingW;
    private final Deque<Integer> pendingClicks = new ArrayDeque<>();
    private boolean mousePumping;

    // Smooth throttled volume slider state
    private boolean volDragging;
    private int volMax = 50;
    private int lastVol = -1;
    private boolean lastMuted;
    private int pendingVol = -1;
    private boolean volPumping;
    private long lastVolSendAt;
    private boolean nowIsPlaying;

    private JSONArray cachedApps = new JSONArray();
    private JSONArray cachedInputs = new JSONArray();
    private JSONArray cachedPhotos = new JSONArray();
    private AppUpdateChecker updateChecker;
    private String connectedTvVersion = "";
    private String connectedTvdVersion = "";
    private String bundledTvVersion = "";
    private String bundledTvdVersion = "";
    private LinearLayout tvUpdateCardView;
    private TextView tvUpdateSubView;

    private View rootHeader;
    private TextView statusDot;
    private TextView statusText;
    private View cctvQuickBtn;
    private View aiQuickBtn;
    private View refreshBtn;
    private View powerQuickBtn;
    private TextView simpleWakeBadge;
    private TextView simpleExitBtn;

    // AI Voice Assistant + Wake Word ("Hey Rox" / "Oye Rox") state
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean ttsSpeaking;
    private boolean aiTtsEnabled = true;
    private boolean wakeEnabledSimple = true;
    private boolean wakeEnabledFull;
    private boolean audioPermAsked;
    private boolean activityResumed;
    private boolean aiMicActive;
    private String aiProvider = AiAssistant.PROV_GEMINI;
    private String aiLocalUrl = "http://192.168.1.100:11434/v1/chat/completions";
    private int ramMemeIdx;
    private WakeWordEngine wakeEngine;
    private SpeechRecognizer inlineSr;
    private final JSONArray aiHistory = new JSONArray();
    private TextView aiStatusText;
    private TextView aiTestStatusText;
    private TextView aiTestKeyBtn;
    private TextView aiClearKeyBtn;
    private TextView aiProviderBtn;
    private EditText aiKeyInput;
    private EditText aiLocalUrlInput;
    private EditText aiModelInput;
    private TextView aiDialogUser;
    private TextView aiDialogReply;
    private TextView aiStepsText;
    private TextView aiMicLabel;
    private VoiceOrbView aiOrb;
    private RoxAuraView rootAura;
    private RoxAuraView aiAura;
    private Dialog aiDialog;
    private boolean wokeFromEngine;
    private long wakeBurstUntilMs;

    private View pairScreen;
    private EditText pairIpInput;
    private TextView pairFindBtn;
    private TextView pairBtn;
    private TextView pairWaitText;

    private View appShell;
    private View simpleScreen;
    private LinearLayout navContainer;
    private LinearLayout navBarRow;
    private View remoteTab;
    private ScrollView appsTab;
    private ScrollView photosTab;
    private ScrollView moreTab;

    private TextView remoteMsg;
    private NowPlayingCard fullNowCard;
    private NowPlayingCard simpleNowCard;
    private String lastNowTitle = "";
    private String lastNowArtist = "";
    private String lastNowApp = "";
    private boolean nowBuffering;
    private long sleepTimerEndMs;
    private int tvScreenWidth = 1280;
    private int tvScreenHeight = 720;

    private TrackpadView trackpadView;
    private DpadView dpadView;
    private LinearLayout mouseContainer;
    private MouseView mouseView;
    private SlidingSegView remoteSeg;

    private SplitPillRow splitPillRow;
    private int splitPillSide = SplitPillState.SIDE_VOLUME;
    private String splitPillPeer = "";
    private String pairRecordId = "";
    private String pairRecordBinding = "";
    private BrightnessControl brightnessControl;
    private final BrightnessControl.Observer brightnessObserver = new BrightnessControl.Observer() {
        @Override public void onState(int percent, boolean known, String scope, String hardware, boolean sending) {
            if (splitPillRow != null) splitPillRow.updateBrightnessState(percent, known);
        }
        @Override public void onFeedback(String message, boolean isError) {
            toast(message);
        }
        @Override public void onUnauth() {
            forgetLocal();
        }
    };
    private FrameLayout volMuteBtn;
    private UiKit.IconView volMuteIcon;
    private SeekBar volSeek;
    private TextView volValText;

    private LinearLayout imeBar;
    private TextView imeTitle;
    private TextView imeSpeakBtn;

    private static final class TvChannel {
        final int num;
        final String name;
        final String genre;
        final boolean custom;
        TvChannel(int num, String name, String genre, boolean custom) {
            this.num = num;
            this.name = name;
            this.genre = genre;
            this.custom = custom;
        }
    }

    private LinearLayout remoteDpadSlot;
    private LinearLayout remoteFwHeader;
    private SlidingSegView remoteFwSeg;
    private TextView remoteNumpadPreview;
    private LinearLayout remoteNumpadWrap;
    private LinearLayout remoteNumpadGrid;

    private LinearLayout simplePadSlot;
    private LinearLayout simpleFwHeader;
    private SlidingSegView simpleFwSeg;
    private TextView simpleNumpadPreview;
    private LinearLayout simpleNumpadWrap;
    private LinearLayout simpleNumpadGrid;
    private DpadView simpleDpadView;
    private GridLayout simpleQuickGrid;

    private final StringBuilder channelBuf = new StringBuilder();
    private boolean fastwayActive;
    private String currentFgPkg = "";
    private long fastwayActiveSinceMs;
    private int manualTuneSeq;
    private boolean fastwayForceDpad;
    private boolean simpleForceDpad;
    private List<TvChannel> fastwayChannels;
    private Set<String> favChannels;
    private EditText activeSimpleChSearch;

    private EditText kbInput;
    private String kbPrev = "";
    private boolean suppressKbWatcher;
    private boolean imeActive;
    private boolean imeDismissed;
    private boolean imeIsPassword;
    private boolean imeIsSearch;
    private int imeFalseStreak;
    private int lastInsetBottom;
    private boolean lastKbOpen;
    private final Runnable clearChannelBuf = () -> {
        channelBuf.setLength(0);
        updateChannelPreviews();
    };

    private LinearLayout inputsRow;
    private GridLayout appsGrid;
    private GridLayout photosGrid;
    private TextView photosSub;

    private TextView healthRamText;
    private ProgressBar healthRamBar;
    private TextView healthStorageText;
    private ProgressBar healthStorageBar;
    private TextView healthUptimeText;
    private TextView healthRefreshBtn;
    private LinearLayout runningAppsBox;
    private Switch simpleSwitch;
    private View undoCardView;

    private TextView learnedSubView;
    private LearnedPlaybookStore learnedStore;
    private TextView connIpText;

    private TextView moreAiSubView;
    private TextView moreSetupSubView;
    private TextView moreAdvancedSubView;
    private TextView moreAdvancedBadgeView;

    private final List<TabButton> tabButtons = new ArrayList<>();
    private final Runnable remotePoll = this::checkRemote;
    private final Runnable nowPoll = this::loadNowPlaying;
    private final Runnable imePoll = this::loadImeState;
    private final Runnable volFlushRunnable = this::pumpVolume;

    private static final class PhotoJob {
        Uri uri;
        String photoId;
        String replaceId;
        boolean keepOriginal;
    }
    private final Deque<PhotoJob> photoQueue = new ArrayDeque<>();
    private int photoQueueTotal;

    private static final class TabButton {
        final String id;
        final FrameLayout pill;
        final UiKit.IconView icon;
        final TextView label;
        TabButton(String id, FrameLayout pill, UiKit.IconView icon, TextView label) {
            this.id = id;
            this.pill = pill;
            this.icon = icon;
            this.label = label;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        setTheme(RoxTheme.fullscreenTheme(this));
        super.onCreate(savedInstanceState);
        colors = new UiKit.Colors(this);
        prefs = getSharedPreferences("tvremote", MODE_PRIVATE);
        hapticsEnabled = prefs.getBoolean("haptics", true);
        aiTtsEnabled = prefs.getBoolean("ai_tts", true);
        wakeEnabledSimple = prefs.getBoolean("wake_simple", true);
        wakeEnabledFull = prefs.getBoolean("wake_full", false);
        // Migrate legacy Gemini key into encrypted per-provider storage and remove plaintext legacy entry
        SecureKeyStore.migrateLegacyGeminiKey(prefs);
        aiProvider = prefs.getString("ai_provider", AiAssistant.PROV_GEMINI);
        aiLocalUrl = prefs.getString("ai_local_url", "http://192.168.1.100:11434/v1/chat/completions");
        quickInputLabel = sanitizeQuickLabel(prefs.getString("quick_input_label", "CCTV"));
        quickInputName = prefs.getString("quick_input_name", "CCTV Viewer (NVR)");
        quickInputIcon = prefs.getString("quick_input_icon", UiKit.IconView.CCTV);
        simpleMode = prefs.getBoolean("simple_mode", false);
        padMode = prefs.contains("pad_mode") ? prefs.getInt("pad_mode", 0)
                : (prefs.getBoolean("use_dpad", false) ? 1 : 0);
        currentTab = prefs.getString("tab", TAB_REMOTE);
        String ip = prefs.getString("tv_ip", DEFAULT_TV_IP);
        String token = SecureKeyStore.getSecret(prefs, "token");
        api = new TvApi(ip, token);
        brightnessControl = new BrightnessControl(
                SystemClock::uptimeMillis,
                new BrightnessControl.Scheduler() {
                    @Override public void postDelayed(Runnable task, long delayMs) { main.postDelayed(task, delayMs); }
                    @Override public void remove(Runnable task) { main.removeCallbacks(task); }
                },
                new BrightnessControl.Transport() {
                    @Override public boolean isPaired() { return !api.getToken().isEmpty(); }
                    @Override public String peerKey() { return api.getHost() + "|" + api.getToken(); }
                    @Override public boolean get(BrightnessControl.Callback cb) {
                        TvApi peer = api.pairedSnapshot();
                        if (peer == null || destroyed || netPool.isShutdown()) return false;
                        try {
                            netPool.execute(() -> {
                                TvApi.ApiResponse r = peer.brightness();
                                main.post(() -> cb.onComplete(r.code, r.json, r.message()));
                            });
                            return true;
                        } catch (java.util.concurrent.RejectedExecutionException e) {
                            return false;
                        }
                    }
                    @Override public boolean setPercent(int percent, BrightnessControl.Callback cb) {
                        TvApi peer = api.pairedSnapshot();
                        if (peer == null || destroyed || netPool.isShutdown()) return false;
                        try {
                            netPool.execute(() -> {
                                TvApi.ApiResponse r = peer.setBrightness(percent);
                                main.post(() -> cb.onComplete(r.code, r.json, r.message()));
                            });
                            return true;
                        } catch (java.util.concurrent.RejectedExecutionException e) {
                            return false;
                        }
                    }
                    @Override public boolean reset(BrightnessControl.Callback cb) {
                        TvApi peer = api.pairedSnapshot();
                        if (peer == null || destroyed || netPool.isShutdown()) return false;
                        try {
                            netPool.execute(() -> {
                                TvApi.ApiResponse r = peer.resetBrightness();
                                main.post(() -> cb.onComplete(r.code, r.json, r.message()));
                            });
                            return true;
                        } catch (java.util.concurrent.RejectedExecutionException e) {
                            return false;
                        }
                    }
                });
        if (savedInstanceState != null) {
            String savedPeerId = savedInstanceState.getString("split_pill_peer_id", "");
            String curPeerId = currentPairRecordId();
            splitPillSide = SplitPillState.restoreSide(savedPeerId, curPeerId,
                    savedInstanceState.getInt("split_pill_side", SplitPillState.SIDE_VOLUME));
            splitPillPeer = (splitPillSide == SplitPillState.SIDE_VOLUME && !savedPeerId.equals(curPeerId))
                    ? "" : savedPeerId;
        }
        tvDisplay = new TvDisplayControls(this, api);
        diagnostics = new PhoneDiagnostics(this, prefs, api, netPool,
                () -> pairingBusy || qrPairing || pairScreen.isShown() || (aiKeyInput != null && aiKeyInput.isShown()),
                () -> aiMicActive || (wakeEngine != null && wakeEngine.isActive()));
        bundledTvVersion = readBundledTvVersion();
        bundledTvdVersion = readBundledTvdVersion();
        learnedStore = new LearnedPlaybookStore(this);
        safeNetExec(() -> ApkUpdateInstaller.cleanupStaleUpdates(getApplicationContext()));
        updateChecker = new AppUpdateChecker(new AppUpdateChecker.Prefs() {
            @Override public long getLong(String k, long def) { return prefs.getLong(k, def); }
            @Override public void putLong(String k, long v) { prefs.edit().putLong(k, v).apply(); }
            @Override public String getString(String k, String def) { return prefs.getString(k, def); }
            @Override public void putString(String k, String v) { prefs.edit().putString(k, v).apply(); }
            @Override public boolean getBoolean(String k, boolean def) { return prefs.getBoolean(k, def); }
            @Override public void putBoolean(String k, boolean v) { prefs.edit().putBoolean(k, v).apply(); }
        });

        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        }
        RoxTheme.applyBars(w, colors);

        setContentView(buildRoot());
        safeNetExec(this::ensureChannelsLoaded);
        wakeEngine = new WakeWordEngine(this, trailing -> main.post(() -> {
            UiKit.haptic(this, hapticsEnabled, true);
            main.postDelayed(() -> UiKit.haptic(this, hapticsEnabled, false), 95L);
            wokeFromEngine = true;
            wakeBurstUntilMs = SystemClock.elapsedRealtime() + 700L;
            if (rootAura != null) rootAura.setState(RoxAuraView.WAKE_BURST);
            if (trailing != null && !trailing.isEmpty()) {
                openAiVoice(false);
                runAiCommand(trailing);
            } else {
                openAiVoice(true);
            }
        }));
        try {
            tts = new TextToSpeech(this, status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    tts.setLanguage(new Locale("en", "IN"));
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String id) { ttsSpeaking = true; }
                        @Override public void onDone(String id) {
                            ttsSpeaking = false;
                            main.post(MainActivity.this::syncWakeWord);
                        }
                        @Override public void onError(String id) {
                            ttsSpeaking = false;
                            main.post(MainActivity.this::syncWakeWord);
                        }
                    });
                    ttsReady = true;
                }
            });
        } catch (Exception ignored) {
        }
        handleIncomingIntent(getIntent());

        if (token.isEmpty()) {
            showPairScreen();
            if (!prefs.getBoolean("setup_done", false)) {
                main.post(this::openSetupWizard);
            }
        } else {
            if (!prefs.getBoolean("setup_done", false)) {
                prefs.edit().putBoolean("setup_done", true).apply();
            }
            showAppShell();
            selectTab(currentTab);
            safeFastExec(api::warmFast);
            loadState();
            if (simpleMode || TAB_REMOTE.equals(currentTab)) loadNowPlaying();
            if (!simpleMode && TAB_MORE.equals(currentTab)) loadHealth();
            loadImeState();
            if (!updateChecker.isIgnoredForever()) {
                main.postDelayed(() -> checkForAppUpdates(false), 1800L);
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (splitPillRow != null) {
            splitPillSide = splitPillRow.selectedSide();
            splitPillPeer = currentPairRecordId();
        }
        outState.putInt("split_pill_side", splitPillSide);
        outState.putString("split_pill_peer_id", splitPillPeer);
    }

    private String currentPairRecordId() {
        String tok = api.getToken();
        if (tok == null || tok.isEmpty()) return "";
        String binding = api.getHost() + "|" + tok;
        if (binding.equals(pairRecordBinding) && !pairRecordId.isEmpty()) {
            return pairRecordId;
        }
        String saved = prefs.getString("pair_record_id", "");
        if (saved.isEmpty()) {
            saved = SplitPillState.newOpaquePeerId();
            prefs.edit().putString("pair_record_id", saved).apply();
        }
        pairRecordBinding = binding;
        pairRecordId = saved;
        return saved;
    }

    private void rotatePairRecordId() {
        String tok = api.getToken();
        String fresh = (tok == null || tok.isEmpty()) ? "" : SplitPillState.newOpaquePeerId();
        pairRecordId = fresh;
        pairRecordBinding = (tok == null || tok.isEmpty()) ? "" : (api.getHost() + "|" + tok);
        splitPillSide = SplitPillState.SIDE_VOLUME;
        splitPillPeer = fresh;
        SharedPreferences.Editor ed = prefs.edit();
        if (fresh.isEmpty()) ed.remove("pair_record_id");
        else ed.putString("pair_record_id", fresh);
        ed.apply();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        diagnostics.onResume();
        refreshUndoCardVisibility();
        if (!api.getToken().isEmpty()) {
            safeFastExec(api::warmFast);
            loadState();
            if (simpleMode) {
                loadNowPlaying();
                if (simpleNowCard != null) simpleNowCard.resumeAnimationsIfNeeded();
            } else if (TAB_REMOTE.equals(currentTab)) {
                checkRemote();
                loadNowPlaying();
                if (brightnessControl != null) brightnessControl.refreshIfStale();
                if (fullNowCard != null) fullNowCard.resumeAnimationsIfNeeded();
            } else if (TAB_MORE.equals(currentTab)) {
                loadHealth();
            }
            loadImeState();
            syncWakeWord();
        }
    }

    @Override
    protected void onPause() {
        diagnostics.onPause();
        super.onPause();
        activityResumed = false;
        if (wakeEngine != null) wakeEngine.stop();
        if (rootAura != null) rootAura.setState(RoxAuraView.HIDDEN);
        if (fullNowCard != null) fullNowCard.pauseAnimations();
        if (simpleNowCard != null) simpleNowCard.pauseAnimations();
        stopInlineMic();
        main.removeCallbacks(remotePoll);
        main.removeCallbacks(nowPoll);
        main.removeCallbacks(imePoll);
        main.removeCallbacks(volFlushRunnable);
        if (brightnessControl != null) brightnessControl.onPauseOrTabExit();
        if (splitPillRow != null) splitPillRow.settle();
        safeFastExec(api::closeFast);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (brightnessControl != null) {
            brightnessControl.removeObserver(brightnessObserver);
            brightnessControl.clearPeer();
        }
        if (splitPillRow != null) splitPillRow.settle();
        tvDisplay.close();
        diagnostics.onDestroy();
        if (isFinishing()) {
            ApkUpdateInstaller.cancelActiveSession();
        }
        super.onDestroy();
        activityResumed = false;
        if (wakeEngine != null) wakeEngine.stop();
        if (rootAura != null) rootAura.setState(RoxAuraView.HIDDEN);
        if (fullNowCard != null) fullNowCard.pauseAnimations();
        if (simpleNowCard != null) simpleNowCard.pauseAnimations();
        stopInlineMic();
        main.removeCallbacksAndMessages(null);
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {}
            tts = null;
        }
        api.closeFast();
        fastPool.shutdownNow();
        netPool.shutdownNow();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && !api.getToken().isEmpty()
                && (appShell.getVisibility() == View.VISIBLE || simpleScreen.getVisibility() == View.VISIBLE)) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP) {
                pressKey("volup", false);
                return true;
            }
            if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN) {
                pressKey("voldown", false);
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    // ------------------------------------------------------------ root & insets

    UiKit.Colors palette() { return colors; }

    void syncTvAppearance(Appearance choice) { tvDisplay.syncAppearance(choice); }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        if (colors.dark != RoxTheme.isDark(this)) applyAppearance();
    }

    // Replace only the view tree: keep the TV API, pairing session, services and dialog windows.
    void applyAppearance() {
        UiKit.Colors next = new UiKit.Colors(this);
        if (next.dark == colors.dark && next.glass == colors.glass && next.finish == colors.finish) return;
        boolean pairing = pairScreen.getVisibility() == View.VISIBLE;
        CharSequence address = pairIpInput.getText(), status = statusText.getText();
        boolean offline = statusDot.getCurrentTextColor() == colors.error;
        CharSequence photos = photosSub.getText(), inputTitle = imeTitle.getText();
        fullNowCard.pauseAnimations();
        simpleNowCard.pauseAnimations();
        colors = next;
        setTheme(RoxTheme.fullscreenTheme(this));
        RoxTheme.applyBars(getWindow(), colors);
        tabButtons.clear();
        setContentView(buildRoot());
        if (pairing) {
            showPairScreen();
            pairIpInput.setText(address);
            pairBtn.setEnabled(!pairingBusy);
        } else {
            showAppShell();
            statusText.setText(status);
            statusDot.setTextColor(offline ? colors.error : colors.green);
            photosSub.setText(photos);
            renderInputs();
            renderApps();
            renderPhotos();
            selectTab(currentTab);
            if (simpleMode) loadNowPlaying();
            volDragging = false;
            if (lastVol >= 0) displayVolume(lastVol, lastMuted);
            if (imeActive && !imeDismissed) {
                imeBar.setVisibility(View.VISIBLE);
                imeTitle.setText(inputTitle);
                suppressKbWatcher = true;
                if (imeIsPassword) kbInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                kbInput.setText(kbPrev);
                kbInput.setSelection(kbPrev.length());
                suppressKbWatcher = false;
            }
        }
    }

    private View buildRoot() {
        FrameLayout rootFrame = new FrameLayout(this);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackground(RoxTheme.backdrop(colors));

        rootHeader = buildHeader();
        column.addView(rootHeader);

        FrameLayout content = new FrameLayout(this);
        pairScreen = buildPairScreen();
        appShell = buildAppShell();
        simpleScreen = buildSimpleScreen();
        content.addView(pairScreen, matchParent());
        content.addView(appShell, matchParent());
        content.addView(simpleScreen, matchParent());
        column.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Contextual Voice + Keyboard input bar (hidden normally; appears in EVERY mode when TV focuses a text field)
        imeBar = buildImeBar();
        column.addView(imeBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        navContainer = buildNavigationBar();
        column.addView(navContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Explicit Android 11–17 edge-to-edge WindowInsets handling so nav labels never clip
        column.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets sb = insets.getInsets(WindowInsets.Type.systemBars());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                boolean kbOpen = ime.bottom > sb.bottom + dp(40);
                lastInsetBottom = sb.bottom;
                lastKbOpen = kbOpen;
                rootHeader.setPadding(dp(20), sb.top + dp(12), dp(16), dp(8));
                if (kbOpen) {
                    navContainer.setVisibility(View.GONE);
                    v.setPadding(sb.left, 0, sb.right, ime.bottom);
                } else {
                    if (!api.getToken().isEmpty() && !simpleMode) navContainer.setVisibility(View.VISIBLE);
                    navContainer.setPadding(0, 0, 0, sb.bottom);
                    v.setPadding(sb.left, 0, sb.right, 0);
                }
                applyBottomInsets();
            }
            return insets;
        });

        rootFrame.addView(column, matchParent());
        rootAura = new RoxAuraView(this);
        rootFrame.addView(rootAura, matchParent());
        return rootFrame;
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(36), dp(16), dp(8));

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText("Living Room TV");
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setTextSize(19);
        title.setAutoSizeTextTypeUniformWithConfiguration(14, 21, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        title.setTextColor(colors.onSurface);
        title.setTypeface(UiKit.sansMedium());
        title.setLetterSpacing(-0.015f);
        titleBox.addView(title);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(0, dp(2), 0, 0);

        statusDot = new TextView(this);
        statusDot.setText("● ");
        statusDot.setTextSize(9);
        statusDot.setTextColor(colors.onSurfaceMuted);
        statusRow.addView(statusDot);

        statusText = new TextView(this);
        statusText.setText("Not paired");
        statusText.setTextSize(12.5f);
        statusText.setTextColor(colors.onSurfaceVariant);
        statusText.setTypeface(UiKit.sansMedium());
        statusRow.addView(statusText);
        titleBox.addView(statusRow);

        header.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Customizable one-tap HDMI quick toggle pill (defaults to CCTV; long-press to customize)
        LinearLayout cctvBtn = new LinearLayout(this);
        cctvBtn.setOrientation(LinearLayout.HORIZONTAL);
        cctvBtn.setGravity(Gravity.CENTER_VERTICAL);
        cctvBtn.setBackground(UiKit.ripple(this, colors.tertiaryContainer, 99, colors.ripple));
        cctvBtn.setPadding(dp(10), dp(7), dp(11), dp(7));
        quickToggleIconView = new UiKit.IconView(this, quickInputIcon, colors.onTertiaryContainer);
        cctvBtn.addView(quickToggleIconView, new LinearLayout.LayoutParams(dp(16), dp(16)));
        quickToggleLabelView = new TextView(this);
        quickToggleLabelView.setText(quickInputLabel);
        quickToggleLabelView.setMaxWidth(dp(56));
        quickToggleLabelView.setSingleLine(true);
        quickToggleLabelView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        quickToggleLabelView.setTextColor(colors.onTertiaryContainer);
        quickToggleLabelView.setTextSize(12f);
        quickToggleLabelView.setTypeface(UiKit.sansMedium());
        quickToggleLabelView.setPadding(dp(5), 0, 0, 0);
        cctvBtn.addView(quickToggleLabelView);
        cctvBtn.setOnClickListener(v -> openCctv());
        cctvBtn.setOnLongClickListener(v -> {
            UiKit.haptic(this, hapticsEnabled, true);
            showQuickToggleDialog();
            return true;
        });
        UiKit.attachExpressivePress(cctvBtn);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        clp.rightMargin = dp(6);
        cctvQuickBtn = cctvBtn;
        header.addView(cctvBtn, clp);

        // One-tap AI Voice Assistant button (available from every tab!)
        FrameLayout aiBtn = new FrameLayout(this);
        aiBtn.setBackground(UiKit.ripple(this, colors.primaryContainer, 18, colors.ripple));
        aiBtn.addView(new UiKit.IconView(this, UiKit.IconView.MIC, colors.onPrimaryContainer),
                new FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER));
        aiBtn.setContentDescription("AI voice assistant");
        aiBtn.setOnClickListener(v -> openAiVoice(true));
        UiKit.attachExpressivePress(aiBtn);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dp(48), dp(48));
        alp.rightMargin = dp(6);
        aiQuickBtn = aiBtn;
        header.addView(aiBtn, alp);

        FrameLayout refreshWrap = new FrameLayout(this);
        refreshWrap.setBackground(UiKit.ripple(this, colors.surfaceHigh, 18, colors.ripple));
        refreshWrap.addView(new UiKit.IconView(this, UiKit.IconView.REFRESH, colors.onSurfaceVariant),
                new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        refreshWrap.setContentDescription("Refresh");
        refreshWrap.setOnClickListener(v -> {
            UiKit.haptic(this, hapticsEnabled, false);
            loadState();
            if (TAB_REMOTE.equals(currentTab)) {
                checkRemote();
                loadNowPlaying();
            } else if (TAB_MORE.equals(currentTab)) {
                loadHealth();
            }
        });
        UiKit.attachExpressivePress(refreshWrap);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(48), dp(48));
        rlp.rightMargin = dp(6);
        refreshBtn = refreshWrap;
        header.addView(refreshWrap, rlp);

        simpleWakeBadge = pillButton("Rox", colors.primaryContainer, colors.onPrimaryContainer, 11, 7);
        simpleWakeBadge.setTextSize(12);
        simpleWakeBadge.setVisibility(View.GONE);
        simpleWakeBadge.setOnClickListener(v -> {
            if (wakeEnabledSimple && !hasAudioPerm()) {
                audioPermAsked = false;
                syncWakeWord();
            } else {
                openAiVoice(true);
            }
        });
        LinearLayout.LayoutParams swbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        swbLp.rightMargin = dp(6);
        header.addView(simpleWakeBadge, swbLp);

        simpleExitBtn = pillButton("Full", colors.secondaryContainer, colors.onSecondaryContainer, 13, 7);
        simpleExitBtn.setTextSize(12.5f);
        simpleExitBtn.setVisibility(View.GONE);
        simpleExitBtn.setOnClickListener(v -> setSimpleMode(false));
        LinearLayout.LayoutParams seLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        seLp.rightMargin = dp(6);
        header.addView(simpleExitBtn, seLp);

        // Hardware-style Power button (tap = sleep/wake toggle, long-press = confirm restart)
        FrameLayout powerWrap = new FrameLayout(this);
        powerWrap.setContentDescription("Power (long-press to restart TV)");
        powerWrap.setBackground(UiKit.ripple(this, colors.errorContainer, 18, colors.ripple));
        powerWrap.addView(new UiKit.IconView(this, UiKit.IconView.POWER, colors.error),
                new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        powerWrap.setOnClickListener(v -> {
            UiKit.haptic(this, hapticsEnabled, true);
            UiKit.jellyPop(powerWrap, 0.84f, 0.84f, 260);
            safeFastExec(() -> {
                TvApi.ApiResponse r = api.key("power", 1);
                if (!r.isOk()) {
                    r = api.tvSetting("sleep_now", "1");
                }
                if (!r.isOk()) {
                    final String msg = r.message();
                    main.post(() -> toast("Power failed: " + msg));
                }
            });
        });
        powerWrap.setOnLongClickListener(v -> {
            UiKit.haptic(this, hapticsEnabled, true);
            UiKit.jellyPop(powerWrap, 0.78f, 0.78f, 360);
            RoxTheme.alert(MainActivity.this)
                    .setTitle("Restart TV?")
                    .setMessage("Long press detected — reboot the Living Room TV now?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Restart", (d, w) -> applyHealthFix("reboot", null, "Restarting TV…"))
                    .show();
            return true;
        });
        UiKit.attachExpressivePress(powerWrap);
        powerQuickBtn = powerWrap;
        header.addView(powerWrap, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return header;
    }

    // ------------------------------------------------------------ pairing

    private View buildPairScreen() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(24), dp(18), dp(24));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.shape(this, colors.surfaceContainer, 28));
        card.setPadding(dp(22), dp(24), dp(22), dp(24));

        TextView title = new TextView(this);
        title.setText("Pair this phone");
        title.setTextSize(22);
        title.setTextColor(colors.onSurface);
        title.setTypeface(UiKit.sansMedium());
        card.addView(title);

        TextView desc = new TextView(this);
        desc.setText("Make sure this phone and the TV are on the same Wi-Fi, then press Allow on the TV remote once.");
        desc.setTextSize(14);
        desc.setTextColor(colors.onSurfaceVariant);
        desc.setLineSpacing(dp(2), 1.05f);
        desc.setPadding(0, dp(8), 0, dp(20));
        card.addView(desc);

        TextView ipLabel = new TextView(this);
        ipLabel.setText("TV IP address");
        ipLabel.setTextSize(12.5f);
        ipLabel.setTextColor(colors.onSurfaceVariant);
        ipLabel.setTypeface(UiKit.sansMedium());
        card.addView(ipLabel);

        LinearLayout ipRow = new LinearLayout(this);
        ipRow.setOrientation(LinearLayout.HORIZONTAL);
        ipRow.setGravity(Gravity.CENTER_VERTICAL);
        ipRow.setPadding(0, dp(6), 0, dp(18));

        pairIpInput = new EditText(this);
        pairIpInput.setText(api.getHost());
        pairIpInput.setHint("192.168.1.6");
        pairIpInput.setHintTextColor(colors.onSurfaceMuted);
        pairIpInput.setTextColor(colors.onSurface);
        pairIpInput.setTextSize(15.5f);
        pairIpInput.setSingleLine(true);
        pairIpInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        pairIpInput.setBackground(UiKit.outlined(this, colors.surfaceLow, 14, colors.outlineVariant, 1));
        pairIpInput.setPadding(dp(14), dp(12), dp(14), dp(12));
        ipRow.addView(pairIpInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View sp = new View(this);
        ipRow.addView(sp, new LinearLayout.LayoutParams(dp(8), 1));

        pairFindBtn = pillButton("Find TV", colors.secondaryContainer, colors.onSecondaryContainer, 16, 12);
        pairFindBtn.setOnClickListener(v -> autoDiscover(pairIpInput, pairFindBtn));
        ipRow.addView(pairFindBtn);
        card.addView(ipRow);

        pairBtn = pillButton("Pair with TV", colors.primary, colors.onPrimary, 18, 15);
        pairBtn.setGravity(Gravity.CENTER);
        pairBtn.setOnClickListener(v -> startPairing());
        card.addView(pairBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView scanQrBtn = pillButton("Scan TV QR", colors.secondaryContainer, colors.onSecondaryContainer, 18, 13);
        scanQrBtn.setGravity(Gravity.CENTER);
        scanQrBtn.setOnClickListener(v -> startQrPairing(null));
        LinearLayout.LayoutParams sqrLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sqrLp.topMargin = dp(10);
        card.addView(scanQrBtn, sqrLp);

        pairWaitText = new TextView(this);
        pairWaitText.setText("On the TV, press Right → OK on Allow…");
        pairWaitText.setTextSize(14);
        pairWaitText.setTextColor(colors.warningFg);
        pairWaitText.setGravity(Gravity.CENTER);
        pairWaitText.setPadding(0, dp(16), 0, 0);
        pairWaitText.setVisibility(View.GONE);
        card.addView(pairWaitText);

        box.addView(card);
        sv.addView(box);
        return sv;
    }

    // ------------------------------------------------------------ main tabs

    private View buildAppShell() {
        FrameLayout shell = new FrameLayout(this);
        remoteTab = buildRemoteTab();
        appsTab = buildAppsTab();
        photosTab = buildPhotosTab();
        moreTab = buildMoreTab();

        shell.addView(remoteTab, matchParent());
        shell.addView(appsTab, matchParent());
        shell.addView(photosTab, matchParent());
        shell.addView(moreTab, matchParent());
        return shell;
    }

    private View buildSimpleScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(4), dp(16), dp(16));
        root.setVisibility(View.GONE);

        // Upgraded Now Playing bar replaces "Speak to TV" (tapping card when idle or inline Mic icon opens Rox)
        simpleNowCard = createNowPlayingCard(true, true);
        LinearLayout.LayoutParams sncLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sncLp.bottomMargin = dp(10);
        root.addView(simpleNowCard, sncLp);

        // 2×3 giant, unmistakable labeled app/input buttons for effortless use
        GridLayout quick = new GridLayout(this);
        quick.setColumnCount(2);
        int sw = getResources().getDisplayMetrics().widthPixels;
        int cellW = (sw - dp(16 * 2 + 10)) / 2;

        String[][] tiles = {
            {"__cctv__", "CCTV (NVR)"},
            {"vzy", "VZY"},
            {"hotstar", "JioHotstar"},
            {"youtube", "YouTube"},
            {"fastway", "Fastway"},
            {"spotify", "Spotify"},
        };
        for (int i = 0; i < tiles.length; i++) {
            final String q = tiles[i][0];
            final String label = tiles[i][1];
            boolean isCctv = "__cctv__".equals(q);
            boolean isPrimary = "vzy".equals(q);
            int bg = isCctv ? colors.tertiaryContainer : (isPrimary ? colors.primaryContainer : colors.surfaceContainer);
            int fg = isCctv ? colors.onTertiaryContainer : (isPrimary ? colors.onPrimaryContainer : colors.onSurface);

            LinearLayout btn = new LinearLayout(this);
            btn.setOrientation(LinearLayout.HORIZONTAL);
            btn.setGravity(Gravity.CENTER);
            btn.setBackground(UiKit.ripple(this, bg, 22, colors.ripple));
            btn.setPadding(dp(12), dp(14), dp(12), dp(14));
            if (isCctv) {
                simpleQuickIconView = new UiKit.IconView(this, quickInputIcon, fg);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(20), dp(20));
                clp.rightMargin = dp(8);
                btn.addView(simpleQuickIconView, clp);
            }
            TextView tv = new TextView(this);
            tv.setText(isCctv ? simpleQuickLabel() : label);
            if (isCctv) simpleQuickLabelView = tv;
            tv.setTextColor(fg);
            tv.setTextSize(16.5f);
            tv.setTypeface(UiKit.sansBold());
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            btn.addView(tv);
            btn.setOnClickListener(v -> {
                if (isCctv) openCctv();
                else openQuickApp(q, label);
            });
            UiKit.attachExpressivePress(btn);

            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = cellW;
            glp.height = dp(60);
            glp.setMargins(i % 2 == 0 ? 0 : dp(10), 0, 0, dp(10));
            quick.addView(btn, glp);
        }
        simpleQuickGrid = quick;
        root.addView(quick);

        simpleDpadView = new DpadView(this, colors, k -> pressKey(k, "ok".equals(k)));
        simplePadSlot = buildFastwayPadSlot(true, simpleDpadView);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        dLp.topMargin = dp(4);
        dLp.bottomMargin = dp(10);
        root.addView(simplePadSlot, dLp);

        LinearLayout navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(0, dp(62), 1f);
        backLp.rightMargin = dp(10);
        LinearLayout.LayoutParams homeLp = new LinearLayout.LayoutParams(0, dp(62), 1f);
        View bigBack = tonalBtn(UiKit.IconView.BACK, "Back", colors.surfaceHigh, colors.onSurface, 26, () -> pressKey("back", true));
        View bigHome = tonalBtn(UiKit.IconView.HOME, "Home", colors.primaryContainer, colors.onPrimaryContainer, 26, this::goHome);
        enlargeBtnText(bigBack, 16.5f);
        enlargeBtnText(bigHome, 16.5f);
        navRow.addView(bigBack, backLp);
        navRow.addView(bigHome, homeLp);
        root.addView(navRow);

        LinearLayout volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams v1 = new LinearLayout.LayoutParams(0, dp(62), 1f);
        v1.rightMargin = dp(8);
        LinearLayout.LayoutParams v2 = new LinearLayout.LayoutParams(0, dp(62), 0.9f);
        v2.rightMargin = dp(8);
        LinearLayout.LayoutParams v3 = new LinearLayout.LayoutParams(0, dp(62), 1f);
        View vd = tonalBtn(UiKit.IconView.VOLDOWN, "Vol −", colors.surfaceContainer, colors.onSurface, 24, () -> pressKey("voldown", false));
        View mu = tonalBtn(UiKit.IconView.MUTE, "Mute", colors.surfaceHigh, colors.onSurfaceVariant, 24, () -> pressKey("mute", true));
        View vu = tonalBtn(UiKit.IconView.VOLUP, "Vol +", colors.surfaceContainer, colors.onSurface, 24, () -> pressKey("volup", false));
        enlargeBtnText(vd, 15.5f);
        enlargeBtnText(mu, 15.5f);
        enlargeBtnText(vu, 15.5f);
        volRow.addView(vd, v1);
        volRow.addView(mu, v2);
        volRow.addView(vu, v3);
        LinearLayout.LayoutParams vrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vrLp.topMargin = dp(10);
        root.addView(volRow, vrLp);

        return root;
    }

    private void enlargeBtnText(View v, float sp) {
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View ch = vg.getChildAt(i);
                if (ch instanceof TextView) {
                    ((TextView) ch).setTextSize(sp);
                    ((TextView) ch).setTypeface(UiKit.sansBold());
                }
            }
        }
    }

    private void openQuickApp(String query, String label) {
        UiKit.haptic(this, hapticsEnabled, true);
        safeNetExec(() -> {
            TvApi.ApiResponse r = api.openApp(query);
            main.post(() -> toast(r.isOk() ? "Opening " + r.json.optString("opened", label) : r.message()));
        });
    }

    private View buildRemoteTab() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(2), dp(16), dp(12));

        // Optional ADB connection banner
        remoteMsg = new TextView(this);
        remoteMsg.setBackground(UiKit.shape(this, colors.warningBg, 16));
        remoteMsg.setTextColor(colors.warningFg);
        remoteMsg.setTextSize(13);
        remoteMsg.setPadding(dp(14), dp(10), dp(14), dp(10));
        remoteMsg.setVisibility(View.GONE);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        msgLp.bottomMargin = dp(8);
        root.addView(remoteMsg, msgLp);

        // Upgraded Now Playing bar (auto-shown when TV reports active media session)
        fullNowCard = createNowPlayingCard(false, false);
        LinearLayout.LayoutParams nowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nowLp.bottomMargin = dp(8);
        root.addView(fullNowCard, nowLp);

        // M3 Expressive sliding pill segmented control (Trackpad | D-Pad | Mouse)
        remoteSeg = new SlidingSegView(
                this,
                new String[]{"Trackpad", "D-Pad", "Mouse"},
                colors.surfaceLow,
                colors.secondaryContainer,
                colors.onSecondaryContainer,
                colors.onSurfaceVariant,
                13.5f,
                4f,
                this::setPadMode
        );
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        segLp.bottomMargin = dp(10);
        root.addView(remoteSeg, segLp);

        // Hero control area (Trackpad / D-pad / Mouse)
        FrameLayout padArea = new FrameLayout(this);
        trackpadView = new TrackpadView(this, colors, k -> pressKey(k, "ok".equals(k)));
        dpadView = new DpadView(this, colors, k -> pressKey(k, "ok".equals(k)));

        mouseContainer = new LinearLayout(this);
        mouseContainer.setOrientation(LinearLayout.VERTICAL);
        mouseView = new MouseView(this, colors, new MouseView.Listener() {
            @Override public void onMove(int dx, int dy) { queueMouseMove(dx, dy); }
            @Override public void onWheel(int w) { queueMouseWheel(w); }
            @Override public void onClick(int btn) {
                UiKit.haptic(MainActivity.this, hapticsEnabled, btn == 1);
                queueMouseClick(btn);
            }
        });
        mouseContainer.addView(mouseView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout mouseBtns = new LinearLayout(this);
        mouseBtns.setOrientation(LinearLayout.HORIZONTAL);
        TextView leftBtn = pillButton("Left Click", colors.primaryContainer, colors.onPrimaryContainer, 12, 10);
        leftBtn.setGravity(Gravity.CENTER);
        leftBtn.setOnClickListener(v -> {
            UiKit.haptic(this, hapticsEnabled, true);
            queueMouseClick(1);
        });
        TextView rightBtn = pillButton("Right / Back", colors.surfaceHigh, colors.onSurface, 12, 10);
        rightBtn.setGravity(Gravity.CENTER);
        rightBtn.setOnClickListener(v -> {
            UiKit.haptic(this, hapticsEnabled, true);
            queueMouseClick(2);
        });
        LinearLayout.LayoutParams lcbLp = new LinearLayout.LayoutParams(0, dp(48), 1.15f);
        lcbLp.rightMargin = dp(8);
        mouseBtns.addView(leftBtn, lcbLp);
        mouseBtns.addView(rightBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams mbRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mbRowLp.topMargin = dp(8);
        mouseContainer.addView(mouseBtns, mbRowLp);

        remoteDpadSlot = buildFastwayPadSlot(false, dpadView);

        padArea.addView(trackpadView, matchParent());
        padArea.addView(remoteDpadSlot, matchParent());
        padArea.addView(mouseContainer, matchParent());
        root.addView(padArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        applyPadMode();

        // Navigation row: Back · emphasized HOME pill · Menu
        LinearLayout navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(0, dp(50), 1f);
        backLp.rightMargin = dp(8);
        LinearLayout.LayoutParams homeLp = new LinearLayout.LayoutParams(0, dp(50), 1.25f);
        homeLp.rightMargin = dp(8);
        LinearLayout.LayoutParams menuLp = new LinearLayout.LayoutParams(0, dp(50), 1f);
        navRow.addView(tonalBtn(UiKit.IconView.BACK, "Back", colors.surfaceHigh, colors.onSurface, 25, () -> pressKey("back", true)), backLp);
        navRow.addView(tonalBtn(UiKit.IconView.HOME, "Home", colors.primaryContainer, colors.onPrimaryContainer, 25, this::goHome), homeLp);
        navRow.addView(tonalBtn(UiKit.IconView.MENU, "Menu", colors.surfaceHigh, colors.onSurface, 25, () -> pressKey("menu", true)), menuLp);
        LinearLayout.LayoutParams navRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        navRowLp.topMargin = dp(10);
        root.addView(navRow, navRowLp);

        // Morphing M3/Glass Split Pill: TV Volume (left) <-> TV Brightness (right), fixed 56 dp height
        String curPeerId = currentPairRecordId();
        int initialSide = SplitPillState.restoreSide(splitPillPeer, curPeerId, splitPillSide);
        splitPillPeer = curPeerId;
        if (splitPillRow != null && brightnessControl != null) {
            brightnessControl.removeObserver(brightnessObserver);
        }
        splitPillRow = new SplitPillRow(this, colors, initialSide, volMax, new SplitPillRow.Callbacks() {
            @Override public void onMuteClick() {
                pressKey("mute", true);
            }
            @Override public void onBrightnessExpanded() {
                splitPillSide = SplitPillState.SIDE_BRIGHTNESS;
                if (brightnessControl != null) brightnessControl.refreshIfStale();
            }
            @Override public void onBrightnessReset() {
                if (brightnessControl != null) brightnessControl.reset();
            }
            @Override public void onBrightnessStartDrag() {
                if (brightnessControl != null) brightnessControl.onUserStartDrag();
            }
            @Override public void onBrightnessProgress(int percent, boolean fromUser, boolean dragging) {
                if (!fromUser || brightnessControl == null) return;
                if (dragging) brightnessControl.onUserProgress(percent);
                else brightnessControl.onUserKeyOrA11yChange(percent);
            }
            @Override public void onBrightnessStopDrag(int percent) {
                if (brightnessControl != null) brightnessControl.onUserStopDrag(percent);
            }
            @Override public void onHaptic() {
                UiKit.haptic(MainActivity.this, hapticsEnabled, false);
            }
        });
        volMuteBtn = splitPillRow.volMuteBtn;
        volMuteIcon = splitPillRow.volMuteIcon;
        volSeek = splitPillRow.volSeek;
        volValText = splitPillRow.volValText;
        styleM3SeekBar(volSeek);
        styleM3SeekBar(splitPillRow.brightSeek);
        volSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                volValText.setText(String.valueOf(progress));
                if (splitPillRow != null) splitPillRow.updateVolumeSemantics(progress, lastMuted);
                if (fromUser) scheduleVolumeSend(progress, false);
            }
            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                volDragging = true;
                if (splitPillRow != null) splitPillRow.setVolumeDragging(true);
            }
            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                volDragging = false;
                if (splitPillRow != null) splitPillRow.setVolumeDragging(false);
                scheduleVolumeSend(sb.getProgress(), true);
                UiKit.haptic(MainActivity.this, hapticsEnabled, false);
            }
        });
        if (brightnessControl != null) {
            brightnessControl.addObserver(brightnessObserver);
        }

        LinearLayout.LayoutParams vsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(SplitPillState.HEIGHT_DP));
        vsLp.topMargin = dp(8);
        root.addView(splitPillRow, vsLp);

        // Connected M3 Expressive Media transport pill
        LinearLayout mediaGroup = new LinearLayout(this);
        mediaGroup.setOrientation(LinearLayout.HORIZONTAL);
        mediaGroup.setBackground(UiKit.shape(this, colors.surfaceContainer, 99));
        mediaGroup.setPadding(dp(4), dp(4), dp(4), dp(4));
        mediaGroup.addView(groupIcon(UiKit.IconView.REW, colors.onSurface, () -> pressKey("rewind", false)), weightLp(1f));
        View pp = groupIcon(UiKit.IconView.PLAYPAUSE, colors.onSecondaryContainer, () -> pressKey("playpause", true));
        pp.setBackground(UiKit.ripple(this, colors.secondaryContainer, 99, colors.ripple));
        mediaGroup.addView(pp, weightLp(1.35f));
        mediaGroup.addView(groupIcon(UiKit.IconView.FWD, colors.onSurface, () -> pressKey("forward", false)), weightLp(1f));

        LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        mrLp.topMargin = dp(10);
        root.addView(mediaGroup, mrLp);

        return root;
    }

    private LinearLayout buildImeBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackground(UiKit.shapeRadii(this, colors.surfaceHigh, 24, 0));
        bar.setPadding(dp(16), dp(12), dp(16), dp(14));
        bar.setVisibility(View.GONE);

        // Header: contextual label + dismiss button
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        imeTitle = new TextView(this);
        imeTitle.setText("Text input on TV");
        imeTitle.setTextColor(colors.onSurfaceVariant);
        imeTitle.setTextSize(12);
        imeTitle.setLetterSpacing(0.03f);
        imeTitle.setTypeface(UiKit.sansMedium());
        head.addView(imeTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout closeBtn = new FrameLayout(this);
        closeBtn.setBackground(UiKit.ripple(this, colors.surfaceHighest, 15, colors.ripple));
        closeBtn.addView(new UiKit.IconView(this, UiKit.IconView.CLOSE, colors.onSurfaceVariant),
                new FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER));
        closeBtn.setOnClickListener(v -> {
            imeDismissed = true;
            hidePhoneKeyboard();
            imeBar.setVisibility(View.GONE);
            applyBottomInsets();
        });
        head.addView(closeBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));
        bar.addView(head);

        // Prominent 2-choice row: Speak (Voice-to-Text) | Type (Open Keyboard)
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout speakBtn = new LinearLayout(this);
        speakBtn.setOrientation(LinearLayout.HORIZONTAL);
        speakBtn.setGravity(Gravity.CENTER);
        speakBtn.setBackground(UiKit.ripple(this, colors.primaryContainer, 99, colors.ripple));
        speakBtn.addView(new UiKit.IconView(this, UiKit.IconView.MIC, colors.onPrimaryContainer),
                new LinearLayout.LayoutParams(dp(19), dp(19)));
        imeSpeakBtn = new TextView(this);
        imeSpeakBtn.setText("Speak");
        imeSpeakBtn.setTextColor(colors.onPrimaryContainer);
        imeSpeakBtn.setTextSize(15);
        imeSpeakBtn.setTypeface(UiKit.sansBold());
        imeSpeakBtn.setPadding(dp(8), 0, 0, 0);
        speakBtn.addView(imeSpeakBtn);
        speakBtn.setOnClickListener(v -> startVoiceInput());
        UiKit.attachExpressivePress(speakBtn);

        LinearLayout typeBtn = new LinearLayout(this);
        typeBtn.setOrientation(LinearLayout.HORIZONTAL);
        typeBtn.setGravity(Gravity.CENTER);
        typeBtn.setBackground(UiKit.ripple(this, colors.secondaryContainer, 99, colors.ripple));
        typeBtn.addView(new UiKit.IconView(this, UiKit.IconView.KEYBOARD, colors.onSecondaryContainer),
                new LinearLayout.LayoutParams(dp(19), dp(19)));
        TextView typeLbl = new TextView(this);
        typeLbl.setText("Type");
        typeLbl.setTextColor(colors.onSecondaryContainer);
        typeLbl.setTextSize(15);
        typeLbl.setTypeface(UiKit.sansBold());
        typeLbl.setPadding(dp(8), 0, 0, 0);
        typeBtn.addView(typeLbl);
        typeBtn.setOnClickListener(v -> focusPhoneKeyboard());
        UiKit.attachExpressivePress(typeBtn);

        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        spLp.rightMargin = dp(8);
        actions.addView(speakBtn, spLp);
        actions.addView(typeBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(8);
        bar.addView(actions, actLp);

        // Live text box + Backspace + Enter/Search button
        LinearLayout kbRow = new LinearLayout(this);
        kbRow.setOrientation(LinearLayout.HORIZONTAL);
        kbRow.setGravity(Gravity.CENTER_VERTICAL);

        kbInput = new EditText(this);
        kbInput.setHint("Type on TV…");
        kbInput.setHintTextColor(colors.onSurfaceMuted);
        kbInput.setTextColor(colors.onSurface);
        kbInput.setTextSize(15);
        kbInput.setSingleLine(true);
        kbInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        kbInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        kbInput.setBackground(UiKit.shape(this, colors.surfaceLow, 99));
        kbInput.setPadding(dp(16), dp(10), dp(16), dp(10));
        kbInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (suppressKbWatcher) return;
                String v = s.toString();
                int i = 0;
                while (i < kbPrev.length() && i < v.length() && kbPrev.charAt(i) == v.charAt(i)) i++;
                int removed = kbPrev.length() - i;
                String added = v.substring(i);
                if (removed > 0) enqueueKey("backspace", removed);
                if (!added.isEmpty()) enqueueText(added);
                kbPrev = v;
            }
        });
        kbInput.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                submitImeEnter();
                return true;
            }
            return false;
        });
        kbRow.addView(kbInput, new LinearLayout.LayoutParams(0, dp(48), 1f));

        FrameLayout delBtn = new FrameLayout(this);
        delBtn.setBackground(UiKit.ripple(this, colors.surfaceLow, 23, colors.ripple));
        delBtn.addView(new UiKit.IconView(this, UiKit.IconView.DEL, colors.onSurfaceVariant),
                new FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER));
        delBtn.setOnClickListener(v -> {
            enqueueKey("backspace", 1);
            UiKit.haptic(this, hapticsEnabled, false);
            if (!kbPrev.isEmpty()) {
                suppressKbWatcher = true;
                kbPrev = kbPrev.substring(0, kbPrev.length() - 1);
                kbInput.setText(kbPrev);
                kbInput.setSelection(kbPrev.length());
                suppressKbWatcher = false;
            }
        });
        UiKit.attachExpressivePress(delBtn);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(48), dp(48));
        dLp.leftMargin = dp(8);
        kbRow.addView(delBtn, dLp);

        FrameLayout goBtn = new FrameLayout(this);
        goBtn.setBackground(UiKit.ripple(this, colors.primary, 23, colors.ripple));
        goBtn.addView(new UiKit.IconView(this, UiKit.IconView.SEND, colors.onPrimary),
                new FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER));
        goBtn.setOnClickListener(v -> submitImeEnter());
        UiKit.attachExpressivePress(goBtn);
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(dp(48), dp(48));
        gLp.leftMargin = dp(8);
        kbRow.addView(goBtn, gLp);

        LinearLayout.LayoutParams kbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        kbLp.topMargin = dp(10);
        bar.addView(kbRow, kbLp);
        return bar;
    }

    /**
     * Unified Fastway slot wrapping BOTH the circular D-Pad and the 123 Numpad beneath one clean,
     * persistent pill header ([ Channels ]  104  [ 123 | D-Pad ]). Zero overlap, smooth jellySwap!
     */
    private LinearLayout buildFastwayPadSlot(boolean isSimple, DpadView dpad) {
        LinearLayout slot = new LinearLayout(this);
        slot.setOrientation(LinearLayout.VERTICAL);

        LinearLayout fwHeader = new LinearLayout(this);
        fwHeader.setOrientation(LinearLayout.HORIZONTAL);
        fwHeader.setGravity(Gravity.CENTER_VERTICAL);
        fwHeader.setVisibility(View.GONE);
        LinearLayout.LayoutParams fhLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fhLp.bottomMargin = dp(8);

        LinearLayout chBtn = new LinearLayout(this);
        chBtn.setOrientation(LinearLayout.HORIZONTAL);
        chBtn.setGravity(Gravity.CENTER_VERTICAL);
        chBtn.setBackground(UiKit.ripple(this, colors.secondaryContainer, 99, colors.ripple));
        chBtn.setMinimumHeight(dp(48));
        chBtn.setPadding(dp(13), dp(9), dp(14), dp(9));
        chBtn.addView(new UiKit.IconView(this, UiKit.IconView.LIST, colors.onSecondaryContainer),
                new LinearLayout.LayoutParams(dp(16), dp(16)));
        TextView chLbl = new TextView(this);
        chLbl.setText("Channels");
        chLbl.setTextColor(colors.onSecondaryContainer);
        chLbl.setTextSize(isSimple ? 14f : 13f);
        chLbl.setTypeface(UiKit.sansBold());
        chLbl.setPadding(dp(6), 0, 0, 0);
        chBtn.addView(chLbl);
        chBtn.setOnClickListener(v -> openChannelList());
        UiKit.attachExpressivePress(chBtn);
        fwHeader.addView(chBtn);

        TextView preview = new TextView(this);
        preview.setText("");
        preview.setTextColor(colors.primary);
        preview.setTextSize(isSimple ? 20f : 18f);
        preview.setTypeface(UiKit.sansBold());
        preview.setGravity(Gravity.CENTER);
        fwHeader.addView(preview, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Clean M3 Expressive sliding capsule toggle: [ 123 | D-Pad ]
        SlidingSegView fwSeg = new SlidingSegView(
                this,
                new String[]{"123", "D-Pad"},
                colors.surfaceLow,
                colors.primaryContainer,
                colors.onPrimaryContainer,
                colors.onSurfaceVariant,
                isSimple ? 13.5f : 12.5f,
                3f,
                idx -> setFastwaySubMode(isSimple, idx == 1)
        );
        fwHeader.addView(fwSeg, new LinearLayout.LayoutParams(dp(isSimple ? 132 : 122), dp(48)));
        slot.addView(fwHeader, fhLp);

        FrameLayout swapArea = new FrameLayout(this);
        swapArea.addView(dpad, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        LinearLayout numWrap = buildInlineNumpad(isSimple);
        numWrap.setVisibility(View.GONE);
        swapArea.addView(numWrap, matchParent());
        slot.addView(swapArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        if (isSimple) {
            simpleFwHeader = fwHeader;
            simpleFwSeg = fwSeg;
            simpleNumpadPreview = preview;
            simpleNumpadWrap = numWrap;
        } else {
            remoteFwHeader = fwHeader;
            remoteFwSeg = fwSeg;
            remoteNumpadPreview = preview;
            remoteNumpadWrap = numWrap;
        }
        return slot;
    }

    private void setFastwaySubMode(boolean isSimple, boolean wantDpad) {
        boolean cur = isSimple ? simpleForceDpad : fastwayForceDpad;
        if (cur == wantDpad) return;
        if (isSimple) simpleForceDpad = wantDpad;
        else fastwayForceDpad = wantDpad;
        UiKit.haptic(this, hapticsEnabled, false);

        SlidingSegView seg = isSimple ? simpleFwSeg : remoteFwSeg;
        int wantIdx = wantDpad ? 1 : 0;
        if (seg != null && seg.getSelectedIndex() != wantIdx) seg.setSelectedIndex(wantIdx, true);

        View dpad = isSimple ? simpleDpadView : dpadView;
        View num = isSimple ? simpleNumpadWrap : remoteNumpadWrap;
        if (wantDpad) {
            UiKit.jellySwap(num, dpad, 1f);
        } else {
            UiKit.jellySwap(dpad, num, -1f);
        }
    }

    private LinearLayout buildInlineNumpad(boolean isSimple) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackground(UiKit.shape(this, colors.surfaceContainer, 30));
        bar.setPadding(dp(12), dp(10), dp(12), dp(12));

        // Generous 3×4 M3 Expressive digit grid filling the slot cleanly
        LinearLayout gridWrap = new LinearLayout(this);
        gridWrap.setOrientation(LinearLayout.VERTICAL);
        String[][] rows = {
            {"1", "2", "3"},
            {"4", "5", "6"},
            {"7", "8", "9"},
            {"del", "0", "ok"},
        };
        for (int r = 0; r < rows.length; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 3; c++) {
                final String code = rows[r][c];
                View btn;
                if ("del".equals(code)) {
                    FrameLayout f = new FrameLayout(this);
                    f.setBackground(UiKit.ripple(this, colors.surfaceLow, 22, colors.ripple));
                    f.addView(new UiKit.IconView(this, UiKit.IconView.DEL, colors.onSurfaceVariant),
                            new FrameLayout.LayoutParams(dp(isSimple ? 24 : 22), dp(isSimple ? 24 : 22), Gravity.CENTER));
                    f.setOnClickListener(v -> {
                        pressKey("backspace", false);
                        UiKit.jellyPop(f, 0.90f, 0.88f, 260);
                        if (channelBuf.length() > 0) {
                            channelBuf.deleteCharAt(channelBuf.length() - 1);
                            updateChannelPreviews();
                        }
                    });
                    UiKit.attachExpressivePress(f);
                    btn = f;
                } else if ("ok".equals(code)) {
                    TextView tv = pillButton("OK", colors.primaryContainer, colors.onPrimaryContainer, 8, 8);
                    tv.setBackground(UiKit.ripple(this, colors.primaryContainer, 22, colors.ripple));
                    tv.setTextSize(isSimple ? 19f : 17.5f);
                    tv.setTypeface(UiKit.sansBold());
                    tv.setGravity(Gravity.CENTER);
                    tv.setOnClickListener(v -> {
                        pressKey("ok", true);
                        UiKit.jellyPop(tv, 0.88f, 0.90f, 300);
                        main.removeCallbacks(clearChannelBuf);
                        channelBuf.setLength(0);
                        updateChannelPreviews();
                    });
                    btn = tv;
                } else {
                    TextView tv = pillButton(code, colors.surfaceHigh, colors.onSurface, 8, 8);
                    tv.setBackground(UiKit.ripple(this, colors.surfaceHigh, 22, colors.ripple));
                    tv.setTextSize(isSimple ? 24f : 22f);
                    tv.setTypeface(UiKit.sansBold());
                    tv.setGravity(Gravity.CENTER);
                    tv.setOnClickListener(v -> {
                        pressKey(code, false);
                        if (channelBuf.length() >= 4) channelBuf.setLength(0);
                        channelBuf.append(code);
                        updateChannelPreviews();
                        TextView pv = isSimple ? simpleNumpadPreview : remoteNumpadPreview;
                        if (pv != null) UiKit.jellyPop(pv, 0.82f, 0.82f, 260);
                        main.removeCallbacks(clearChannelBuf);
                        main.postDelayed(clearChannelBuf, 2800);
                    });
                    btn = tv;
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c < 2) lp.rightMargin = dp(8);
                row.addView(btn, lp);
            }
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            if (r > 0) rLp.topMargin = dp(8);
            gridWrap.addView(row, rLp);
        }
        if (isSimple) simpleNumpadGrid = gridWrap;
        else remoteNumpadGrid = gridWrap;
        bar.addView(gridWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // CH− / CH+ strip
        LinearLayout chRow = new LinearLayout(this);
        chRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView chDown = pillButton("CH −", colors.surfaceLow, colors.onSurface, 12, 8);
        chDown.setTextSize(isSimple ? 15f : 14f);
        chDown.setTypeface(UiKit.sansBold());
        chDown.setGravity(Gravity.CENTER);
        chDown.setOnClickListener(v -> pressKey("chdown", false));
        TextView chUp = pillButton("CH +", colors.surfaceLow, colors.onSurface, 12, 8);
        chUp.setTextSize(isSimple ? 15f : 14f);
        chUp.setTypeface(UiKit.sansBold());
        chUp.setGravity(Gravity.CENTER);
        chUp.setOnClickListener(v -> pressKey("chup", false));
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(0, dp(isSimple ? 46 : 42), 1f);
        c1.rightMargin = dp(8);
        chRow.addView(chDown, c1);
        chRow.addView(chUp, new LinearLayout.LayoutParams(0, dp(isSimple ? 46 : 42), 1f));
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chLp.topMargin = dp(9);
        bar.addView(chRow, chLp);

        return bar;
    }

    private void updateChannelPreviews() {
        String s = channelBuf.toString();
        if (remoteNumpadPreview != null) remoteNumpadPreview.setText(s);
        if (simpleNumpadPreview != null) simpleNumpadPreview.setText(s);
    }

    private void applySimplePadMode() {
        if (simpleDpadView == null || simpleNumpadWrap == null) return;
        boolean showNum = fastwayActive && !simpleForceDpad;
        if (simpleFwHeader != null) simpleFwHeader.setVisibility(fastwayActive ? View.VISIBLE : View.GONE);
        int wantIdx = showNum ? 0 : 1;
        if (simpleFwSeg != null && simpleFwSeg.getSelectedIndex() != wantIdx) simpleFwSeg.setSelectedIndex(wantIdx, false);
        simpleDpadView.setVisibility(showNum ? View.GONE : View.VISIBLE);
        simpleNumpadWrap.setVisibility(showNum ? View.VISIBLE : View.GONE);
    }

    private void applyBottomInsets() {
        boolean imeVisible = imeBar != null && imeBar.getVisibility() == View.VISIBLE;
        if (imeVisible) {
            int extraBottom = (simpleMode && !lastKbOpen) ? lastInsetBottom + dp(12) : dp(12);
            imeBar.setPadding(dp(16), dp(12), dp(16), extraBottom);
            simpleScreen.setPadding(dp(16), dp(4), dp(16), dp(6));
        } else {
            simpleScreen.setPadding(dp(16), dp(4), dp(16), (lastKbOpen ? 0 : lastInsetBottom) + dp(24));
        }
    }

    private void submitImeEnter() {
        enqueueKey("enter", 1);
        suppressKbWatcher = true;
        kbInput.setText("");
        kbPrev = "";
        suppressKbWatcher = false;
        hidePhoneKeyboard();
        UiKit.haptic(this, hapticsEnabled, true);
    }

    private void focusPhoneKeyboard() {
        UiKit.haptic(this, hapticsEnabled, false);
        kbInput.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(kbInput, InputMethodManager.SHOW_IMPLICIT);
    }

    private void hidePhoneKeyboard() {
        kbInput.clearFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(kbInput.getWindowToken(), 0);
    }

    private void startVoiceInput() {
        UiKit.haptic(this, hapticsEnabled, true);
        try {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault());
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, imeIsSearch ? "Speak to search on TV" : "Speak to type on TV");
            startActivityForResult(i, REQ_VOICE_INPUT);
        } catch (Exception e) {
            toast("Voice input not available on this phone");
        }
    }

    private TextView makeSegPill(String text, Runnable onTap) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13.5f);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(UiKit.sansMedium());
        tv.setPadding(0, dp(8), 0, dp(8));
        tv.setOnClickListener(v -> onTap.run());
        return tv;
    }

    private void styleM3SeekBar(SeekBar sb) {
        GradientDrawable bg = UiKit.shape(this, colors.surfaceHighest, 99);
        bg.setSize(-1, dp(10));
        GradientDrawable fill = UiKit.shape(this, colors.primary, 99);
        fill.setSize(-1, dp(10));
        ClipDrawable clip = new ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable ld = new LayerDrawable(new android.graphics.drawable.Drawable[]{bg, clip});
        ld.setId(0, android.R.id.background);
        ld.setId(1, android.R.id.progress);
        ld.setLayerHeight(0, dp(10));
        ld.setLayerHeight(1, dp(10));
        ld.setLayerGravity(0, Gravity.CENTER_VERTICAL);
        ld.setLayerGravity(1, Gravity.CENTER_VERTICAL);
        sb.setProgressDrawable(ld);

        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setSize(dp(20), dp(20));
        thumb.setColor(colors.primary);
        thumb.setStroke(dp(3), colors.surfaceContainer);
        sb.setThumb(thumb);
    }

    private void styleM3Progress(ProgressBar pb, int fillColor) {
        GradientDrawable bg = UiKit.shape(this, colors.surfaceHighest, 99);
        GradientDrawable fill = UiKit.shape(this, fillColor, 99);
        ClipDrawable clip = new ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable ld = new LayerDrawable(new android.graphics.drawable.Drawable[]{bg, clip});
        ld.setId(0, android.R.id.background);
        ld.setId(1, android.R.id.progress);
        pb.setProgressDrawable(ld);
    }

    private LinearLayout.LayoutParams weightLp(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, w);
    }

    private View groupIcon(String icon, int tint, Runnable action) {
        FrameLayout f = new FrameLayout(this);
        f.setBackground(UiKit.ripple(this, Color.TRANSPARENT, 99, colors.ripple));
        f.addView(new UiKit.IconView(this, icon, tint), new FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER));
        f.setContentDescription(icon.equals(UiKit.IconView.REW) ? "Rewind" :
                icon.equals(UiKit.IconView.FWD) ? "Fast forward" : "Play or pause");
        f.setOnClickListener(v -> action.run());
        UiKit.attachExpressivePress(f);
        return f;
    }

    private View tonalBtn(String icon, String label, int bg, int fg, float radiusDp, Runnable action) {
        LinearLayout btn = new LinearLayout(this);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(UiKit.ripple(this, bg, radiusDp, colors.ripple));
        btn.addView(new UiKit.IconView(this, icon, fg), new LinearLayout.LayoutParams(dp(19), dp(19)));
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(fg);
        tv.setTextSize(14);
        tv.setTypeface(UiKit.sansMedium());
        tv.setPadding(dp(7), 0, 0, 0);
        btn.addView(tv);
        btn.setOnClickListener(v -> action.run());
        UiKit.attachExpressivePress(btn);
        return btn;
    }

    private void setPadMode(int mode) {
        if (padMode == mode) return;
        int prev = padMode;
        padMode = mode;
        prefs.edit().putInt("pad_mode", mode).apply();
        if (remoteSeg != null && remoteSeg.getSelectedIndex() != mode) remoteSeg.setSelectedIndex(mode, true);
        View padOut = prev == 0 ? trackpadView : (prev == 1 ? remoteDpadSlot : mouseContainer);
        View padIn = mode == 0 ? trackpadView : (mode == 1 ? remoteDpadSlot : mouseContainer);
        boolean showNum = fastwayActive && !fastwayForceDpad;
        if (remoteFwHeader != null) remoteFwHeader.setVisibility(fastwayActive ? View.VISIBLE : View.GONE);
        int wantIdx = showNum ? 0 : 1;
        if (remoteFwSeg != null && remoteFwSeg.getSelectedIndex() != wantIdx) remoteFwSeg.setSelectedIndex(wantIdx, false);
        dpadView.setVisibility(showNum ? View.GONE : View.VISIBLE);
        remoteNumpadWrap.setVisibility(showNum ? View.VISIBLE : View.GONE);
        UiKit.jellySwap(padOut, padIn, mode > prev ? 1f : -1f);
        UiKit.haptic(this, hapticsEnabled, false);
    }

    private void applyPadMode() {
        boolean showNum = fastwayActive && !fastwayForceDpad;
        trackpadView.setVisibility(padMode == 0 ? View.VISIBLE : View.GONE);
        remoteDpadSlot.setVisibility(padMode == 1 ? View.VISIBLE : View.GONE);
        mouseContainer.setVisibility(padMode == 2 ? View.VISIBLE : View.GONE);

        if (remoteFwHeader != null) remoteFwHeader.setVisibility(fastwayActive ? View.VISIBLE : View.GONE);
        int wantIdx = showNum ? 0 : 1;
        if (remoteFwSeg != null && remoteFwSeg.getSelectedIndex() != wantIdx) remoteFwSeg.setSelectedIndex(wantIdx, false);
        dpadView.setVisibility(showNum ? View.GONE : View.VISIBLE);
        remoteNumpadWrap.setVisibility(showNum ? View.VISIBLE : View.GONE);

        if (remoteSeg != null && remoteSeg.getSelectedIndex() != padMode) remoteSeg.setSelectedIndex(padMode, false);
    }

    private ScrollView buildAppsTab() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(24));

        box.addView(sectionLabel("INPUTS"));
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        inputsRow = new LinearLayout(this);
        inputsRow.setOrientation(LinearLayout.HORIZONTAL);
        inputsRow.setPadding(0, dp(2), 0, dp(8));
        hsv.addView(inputsRow);
        box.addView(hsv);

        TextView appsTitle = sectionLabel("APPS");
        appsTitle.setPadding(0, dp(16), 0, dp(8));
        box.addView(appsTitle);

        appsGrid = new GridLayout(this);
        appsGrid.setColumnCount(2);
        box.addView(appsGrid);

        sv.addView(box);
        return sv;
    }

    private ScrollView buildPhotosTab() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(24));

        box.addView(tvDisplay.build());
        TextView wallpapers = sectionLabel("TV WALLPAPERS");
        wallpapers.setPadding(dp(4), dp(18), 0, dp(8));
        box.addView(wallpapers);
        photosSub = new TextView(this);
        photosSub.setText("Tap any photo to show it now, re-frame, replace, or remove it.");
        photosSub.setTextSize(13.5f);
        photosSub.setTextColor(colors.onSurfaceVariant);
        photosSub.setPadding(0, dp(2), 0, dp(14));
        box.addView(photosSub);

        TextView addBtn = pillButton("Add photos", colors.primary, colors.onPrimary, 16, 13);
        addBtn.setGravity(Gravity.CENTER);
        addBtn.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(i, REQ_ADD_PHOTOS);
        });
        box.addView(addBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        photosGrid = new GridLayout(this);
        photosGrid.setColumnCount(3);
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gp.topMargin = dp(16);
        box.addView(photosGrid, gp);

        sv.addView(box);
        return sv;
    }

    private ScrollView buildMoreTab() {
        // Hosted sheets build on open so an appearance change never redirects their callbacks.
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(false);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(12));

        // Compact 6-row everyday menu (fits within phone viewport without scrolling when Advanced is closed).
        LinearLayout tvSetRow = MoreAdvancedSheet.buildCompactMoreRow(
                this, colors,
                "TV Settings", "Audio, display, HDMI, Private DNS & power",
                "Open", colors.secondaryContainer, colors.onSecondaryContainer, 22, 6,
                () -> new TvSettingsDialog(this, colors, api, netPool, hapticsEnabled, brightnessControl).show());
        box.addView(tvSetRow);

        LinearLayout aiRow = MoreAdvancedSheet.buildCompactMoreRow(
                this, colors,
                "AI Voice Assistant", "Instant offline mode · wake & TTS",
                "Open", colors.surfaceHigh, colors.onSurface, 6, 6,
                () -> MoreAdvancedSheet.showHostedView(
                        this, colors, "AI Voice Assistant",
                        "Provider, keys, wake word & spoken replies",
                        buildAiSheetContent(), this::refreshAiSettingsUi));
        moreAiSubView = (TextView) ((LinearLayout) aiRow.getChildAt(0)).getChildAt(1);
        LinearLayout.LayoutParams r2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2.topMargin = dp(colors.glass ? 8 : 2);
        box.addView(aiRow, r2);

        LinearLayout wallRow = MoreAdvancedSheet.buildCompactMoreRow(
                this, colors,
                "Wallpaper / Photos", "Manage TV backdrop photos",
                "Open", colors.surfaceHigh, colors.onSurface, 6, 6,
                () -> selectTab(TAB_PHOTOS));
        LinearLayout.LayoutParams r3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r3.topMargin = dp(colors.glass ? 8 : 2);
        box.addView(wallRow, r3);

        LinearLayout setupRow = MoreAdvancedSheet.buildCompactMoreRow(
                this, colors,
                "Setup & Pairing", "Connection, quick input & simple mode",
                "Open", colors.surfaceHigh, colors.onSurface, 6, 6,
                () -> MoreAdvancedSheet.showSetupPairing(this, colors, new MoreAdvancedSheet.SetupPairingCallbacks() {
                    @Override public String connectionSummary() { return "Living Room TV · " + api.getHost() + ":" + TvApi.PORT; }
                    @Override public String quickHdmiSummary() { return quickInputLabel + " · " + quickInputName; }
                    @Override public boolean simpleMode() { return simpleMode; }
                    @Override public boolean hapticsEnabled() { return hapticsEnabled; }
                    @Override public void openSetupWizard() { MainActivity.this.openSetupWizard(); }
                    @Override public void changeIp() { showChangeIpDialog(); }
                    @Override public void findTv() {
                        TextView tmp = new TextView(MainActivity.this);
                        autoDiscoverSettings(tmp);
                    }
                    @Override public void editQuickHdmi() { showQuickToggleDialog(); }
                    @Override public void toggleSimpleMode(boolean on) { setSimpleMode(on); }
                    @Override public void toggleHaptics(boolean on) {
                        hapticsEnabled = on;
                        prefs.edit().putBoolean("haptics", on).apply();
                        if (on) UiKit.haptic(MainActivity.this, true, true);
                    }
                    @Override public void unpair() {
                        RoxTheme.alert(MainActivity.this)
                                .setTitle("Unpair this phone?")
                                .setMessage("You'll need to approve pairing on the TV again next time.")
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Unpair", (d, w) -> doUnpair())
                                .show();
                    }
                }));
        moreSetupSubView = (TextView) ((LinearLayout) setupRow.getChildAt(0)).getChildAt(1);
        LinearLayout.LayoutParams r4 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r4.topMargin = dp(colors.glass ? 8 : 2);
        box.addView(setupRow, r4);

        LinearLayout updRow = MoreAdvancedSheet.buildCompactMoreRow(
                this, colors,
                "Check for Updates", "Rox Controller v" + BuildConfig.VERSION_NAME,
                "Check", colors.surfaceHigh, colors.onSurface, 6, 6,
                () -> checkForAppUpdates(true));
        LinearLayout.LayoutParams r5 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r5.topMargin = dp(colors.glass ? 8 : 2);
        box.addView(updRow, r5);

        LinearLayout advRow = MoreAdvancedSheet.buildCompactMoreRow(
                this, colors,
                "Advanced ▸", "Appearance, shortcuts, health & diagnostics",
                "Open", colors.primaryContainer, colors.onPrimaryContainer, 6, 22,
                () -> MoreAdvancedSheet.showAdvanced(this, colors, diagnostics, new MoreAdvancedSheet.AdvancedCallbacks() {
                    @Override public int learnedCount() { return learnedStore == null ? 0 : learnedStore.entryCount(); }
                    @Override public boolean hasRollback() { return TvBackupStore.loadLatest(MainActivity.this) != null; }
                    @Override public boolean tvUpdateAvailable() {
                        return AppUpdateChecker.isTvOutdated(connectedTvVersion, bundledTvVersion)
                                || AppUpdateChecker.isTvdOutdated(connectedTvdVersion, bundledTvdVersion);
                    }
                    @Override public String tvUpdateLabel() {
                        boolean apkOut = AppUpdateChecker.isTvOutdated(connectedTvVersion, bundledTvVersion);
                        return apkOut
                                ? ("TV v" + connectedTvVersion + " → v" + bundledTvVersion)
                                : ("Daemon v" + connectedTvdVersion + " → v" + bundledTvdVersion);
                    }
                    @Override public void openBloatScanner() {
                        int port = prefs.getInt("adb_port", AdbTransport.DEFAULT_PORT);
                        TvBloatScannerDialog.show(MainActivity.this, colors, prefs,
                                api.getHost(), port, currentAiConfig(), MainActivity.this::refreshUndoCardVisibility);
                    }
                    @Override public void openLearnedShortcuts() {
                        LearnedPlaybooksDialog.show(MainActivity.this, colors, learnedStore,
                                MainActivity.this::refreshLearnedCardSub);
                    }
                    @Override public void openTvUpdater() { openTvQuickUpdater(); }
                    @Override public void openUndo() { confirmUndoTvChanges(); }
                    @Override public void openHealth() {
                        MoreAdvancedSheet.showHostedView(
                                MainActivity.this, colors, "TV Health & Quick Fixes",
                                "RAM, storage, running apps & quick maintenance",
                                buildHealthSheetContent(), MainActivity.this::loadHealth);
                    }
                    @Override public void openAbout() { openAboutSheet(); }
                    @Override public void receiveFiles(boolean start) {
                        TvApi peer = api.pairedSnapshot();
                        if (peer == null) { toast("Pair the TV first"); return; }
                        safeNetExec(() -> {
                            TvApi.ApiResponse result = peer.localSend(start);
                            main.post(() -> {
                                if (destroyed || !api.samePairing(peer)) return;
                                toast(result.isOk() ? (start ? "TV ready for LocalSend" : "Receiver stopped")
                                        : result.code == 404 ? "Update the TV launcher first" : result.message());
                            });
                        });
                    }
                    @Override public void watchdog(Boolean desired, java.util.function.Consumer<WatchdogUiState> done) {
                        TvApi peer = api.pairedSnapshot();
                        if (peer == null) {
                            main.post(() -> done.accept(WatchdogUiState.unpaired()));
                            return;
                        }
                        safeNetExec(() -> {
                            TvApi.ApiResponse result = desired == null
                                    ? peer.getWatchdog()
                                    : peer.setWatchdog(desired);
                            WatchdogUiState state = WatchdogUiState.from(result);
                            main.post(() -> {
                                if (destroyed || !api.samePairing(peer)) return;
                                done.accept(state);
                            });
                        });
                    }
                }));
        moreAdvancedSubView = (TextView) ((LinearLayout) advRow.getChildAt(0)).getChildAt(1);
        moreAdvancedBadgeView = (TextView) advRow.getChildAt(1);
        LinearLayout.LayoutParams r6 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r6.topMargin = dp(colors.glass ? 8 : 2);
        box.addView(advRow, r6);

        // Lightweight reference views kept for existing callbacks without cluttering More.
        connIpText = new TextView(this);
        connIpText.setText("Living Room TV · " + api.getHost() + ":" + TvApi.PORT);
        learnedSubView = new TextView(this);
        quickToggleSummaryView = new TextView(this);
        simpleSwitch = new Switch(this);
        undoCardView = new LinearLayout(this);
        tvUpdateCardView = new LinearLayout(this);
        tvUpdateSubView = new TextView(this);
        refreshMoreRows();

        sv.addView(box);
        return sv;
    }

    private LinearLayout buildHealthSheetContent() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout healthHead = new LinearLayout(this);
        healthHead.setOrientation(LinearLayout.HORIZONTAL);
        healthHead.setGravity(Gravity.CENTER_VERTICAL);
        healthHead.setPadding(0, dp(2), 0, dp(10));
        TextView hTitle = sectionLabel("LIVE TV METRICS");
        hTitle.setPadding(dp(4), 0, 0, 0);
        healthHead.addView(hTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        healthRefreshBtn = pillButton("Refresh", colors.surfaceHigh, colors.onSurfaceVariant, 13, 6);
        healthRefreshBtn.setTextSize(12);
        healthRefreshBtn.setOnClickListener(v -> {
            UiKit.haptic(this, hapticsEnabled, false);
            loadHealth();
        });
        healthHead.addView(healthRefreshBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(healthHead);

        LinearLayout metricsCard = new LinearLayout(this);
        metricsCard.setOrientation(LinearLayout.VERTICAL);
        metricsCard.setBackground(UiKit.shapeRadii(this, colors.surfaceLow, 20, 6));
        metricsCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout ramRow = new LinearLayout(this);
        ramRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView ramLbl = new TextView(this);
        ramLbl.setText("RAM");
        ramLbl.setTextColor(colors.onSurface);
        ramLbl.setTextSize(13.5f);
        ramLbl.setTypeface(UiKit.sansMedium());
        healthRamText = new TextView(this);
        healthRamText.setText("Loading…");
        healthRamText.setTextColor(colors.onSurfaceVariant);
        healthRamText.setTextSize(12.5f);
        ramRow.addView(ramLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ramRow.addView(healthRamText);
        metricsCard.addView(ramRow);

        healthRamBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        healthRamBar.setMax(100);
        styleM3Progress(healthRamBar, colors.primary);
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        rbLp.topMargin = dp(6);
        rbLp.bottomMargin = dp(12);
        metricsCard.addView(healthRamBar, rbLp);

        LinearLayout stRow = new LinearLayout(this);
        stRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView stLbl = new TextView(this);
        stLbl.setText("Storage");
        stLbl.setTextColor(colors.onSurface);
        stLbl.setTextSize(13.5f);
        stLbl.setTypeface(UiKit.sansMedium());
        healthStorageText = new TextView(this);
        healthStorageText.setText("—");
        healthStorageText.setTextColor(colors.onSurfaceVariant);
        healthStorageText.setTextSize(12.5f);
        stRow.addView(stLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        stRow.addView(healthStorageText);
        metricsCard.addView(stRow);

        healthStorageBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        healthStorageBar.setMax(100);
        styleM3Progress(healthStorageBar, colors.onSecondaryContainer);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        sbLp.topMargin = dp(6);
        sbLp.bottomMargin = dp(10);
        metricsCard.addView(healthStorageBar, sbLp);

        healthUptimeText = new TextView(this);
        healthUptimeText.setText("Uptime · —");
        healthUptimeText.setTextColor(colors.onSurfaceMuted);
        healthUptimeText.setTextSize(12.5f);
        metricsCard.addView(healthUptimeText);
        box.addView(metricsCard);

        LinearLayout fixesCard = new LinearLayout(this);
        fixesCard.setOrientation(LinearLayout.VERTICAL);
        fixesCard.setBackground(UiKit.shapeRadii(this, colors.surfaceLow, 6, 6));
        fixesCard.setPadding(dp(12), dp(12), dp(12), dp(12));

        LinearLayout fRow1 = new LinearLayout(this);
        fRow1.setOrientation(LinearLayout.HORIZONTAL);
        TextView clearBtn = pillButton("Clear caches", colors.secondaryContainer, colors.onSecondaryContainer, 12, 11);
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setOnClickListener(v -> applyHealthFix("caches", null, "Clearing caches…"));
        TextView closeAppsBtn = pillButton("Close apps", colors.surfaceHigh, colors.onSurface, 12, 11);
        closeAppsBtn.setGravity(Gravity.CENTER);
        closeAppsBtn.setOnClickListener(v -> applyHealthFix("kill", null, "Closing background apps…"));
        LinearLayout.LayoutParams fc1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fc1.rightMargin = dp(8);
        fRow1.addView(clearBtn, fc1);
        fRow1.addView(closeAppsBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        fixesCard.addView(fRow1);

        LinearLayout fRow2 = new LinearLayout(this);
        fRow2.setOrientation(LinearLayout.HORIZONTAL);
        TextView restartBtn = pillButton("Restart Home", colors.surfaceHigh, colors.onSurface, 12, 11);
        restartBtn.setGravity(Gravity.CENTER);
        restartBtn.setOnClickListener(v -> applyHealthFix("restart_launcher", null, "Restarting TV Home…"));
        TextView rebootBtn = pillButton("Reboot TV", colors.errorContainer, colors.error, 12, 11);
        rebootBtn.setGravity(Gravity.CENTER);
        rebootBtn.setOnClickListener(v -> RoxTheme.alert(MainActivity.this)
                .setTitle("Reboot the TV?")
                .setMessage("The TV will restart and reconnect in about a minute.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Reboot", (d, w) -> applyHealthFix("reboot", null, "Rebooting TV…"))
                .show());
        LinearLayout.LayoutParams fc2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fc2.rightMargin = dp(8);
        fRow2.addView(restartBtn, fc2);
        fRow2.addView(rebootBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams fr2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fr2Lp.topMargin = dp(8);
        fixesCard.addView(fRow2, fr2Lp);

        LinearLayout.LayoutParams fixCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fixCardLp.topMargin = dp(2);
        box.addView(fixesCard, fixCardLp);

        runningAppsBox = new LinearLayout(this);
        runningAppsBox.setOrientation(LinearLayout.VERTICAL);
        runningAppsBox.setBackground(UiKit.shapeRadii(this, colors.surfaceLow, 6, 20));
        runningAppsBox.setPadding(dp(16), dp(12), dp(16), dp(12));
        TextView emptyRun = new TextView(this);
        emptyRun.setText("Tap Refresh to check running apps.");
        emptyRun.setTextColor(colors.onSurfaceMuted);
        emptyRun.setTextSize(13);
        runningAppsBox.addView(emptyRun);
        LinearLayout.LayoutParams raLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        raLp.topMargin = dp(2);
        box.addView(runningAppsBox, raLp);
        return box;
    }

    private LinearLayout buildAiSheetContent() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout aiCard = new LinearLayout(this);
        aiCard.setOrientation(LinearLayout.VERTICAL);
        aiCard.setBackground(UiKit.shapeRadii(this, colors.surfaceLow, 20, 6));
        aiCard.setPadding(dp(14), dp(12), dp(14), dp(12));

        aiStatusText = new TextView(this);
        aiStatusText.setTextColor(colors.onSurfaceVariant);
        aiStatusText.setTextSize(12.5f);
        aiStatusText.setLineSpacing(dp(2), 1.05f);
        aiCard.addView(aiStatusText);

        aiProviderBtn = pillButton("", colors.surfaceHigh, colors.onSurface, 14, 10);
        aiProviderBtn.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        aiProviderBtn.setOnClickListener(v -> showAiProviderDialog());
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        pvLp.topMargin = dp(10);
        aiCard.addView(aiProviderBtn, pvLp);

        aiLocalUrlInput = new EditText(this);
        aiLocalUrlInput.setHint("http://192.168.1.100:11434/v1/chat/completions");
        aiLocalUrlInput.setHintTextColor(colors.onSurfaceMuted);
        aiLocalUrlInput.setTextColor(colors.onSurface);
        aiLocalUrlInput.setTextSize(13f);
        aiLocalUrlInput.setSingleLine(true);
        aiLocalUrlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        aiLocalUrlInput.setBackground(UiKit.outlined(this, colors.surfaceContainer, 99, colors.outlineVariant, 1));
        aiLocalUrlInput.setPadding(dp(14), dp(9), dp(14), dp(9));
        LinearLayout.LayoutParams luLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        luLp.topMargin = dp(8);
        aiCard.addView(aiLocalUrlInput, luLp);

        aiModelInput = new EditText(this);
        aiModelInput.setHintTextColor(colors.onSurfaceMuted);
        aiModelInput.setTextColor(colors.onSurface);
        aiModelInput.setTextSize(13f);
        aiModelInput.setSingleLine(true);
        aiModelInput.setBackground(UiKit.outlined(this, colors.surfaceContainer, 99, colors.outlineVariant, 1));
        aiModelInput.setPadding(dp(14), dp(9), dp(14), dp(9));
        LinearLayout.LayoutParams mmLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        mmLp.topMargin = dp(8);
        aiCard.addView(aiModelInput, mmLp);

        LinearLayout keyRow = new LinearLayout(this);
        keyRow.setOrientation(LinearLayout.HORIZONTAL);
        keyRow.setPadding(0, dp(8), 0, 0);
        aiKeyInput = new EditText(this);
        aiKeyInput.setHintTextColor(colors.onSurfaceMuted);
        aiKeyInput.setTextColor(colors.onSurface);
        aiKeyInput.setTextSize(13.5f);
        aiKeyInput.setSingleLine(true);
        aiKeyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        aiKeyInput.setBackground(UiKit.outlined(this, colors.surfaceContainer, 99, colors.outlineVariant, 1));
        aiKeyInput.setPadding(dp(14), dp(9), dp(14), dp(9));
        keyRow.addView(aiKeyInput, new LinearLayout.LayoutParams(0, dp(48), 1f));

        TextView saveKey = pillButton("Save", colors.primary, colors.onPrimary, 14, 9);
        saveKey.setGravity(Gravity.CENTER);
        saveKey.setOnClickListener(v -> {
            AiAssistant.ProviderMeta meta = AiAssistant.metaFor(aiProvider);
            SharedPreferences.Editor ed = prefs.edit();
            String k = aiKeyInput.getText().toString().trim();
            boolean hadSavedKey = !SecureKeyStore.getSecret(prefs, "ai_key_" + aiProvider).isEmpty();
            if (!AiAssistant.PROV_NONE.equals(aiProvider) && !k.isEmpty()) {
                SecureKeyStore.putSecret(ed, "ai_key_" + aiProvider, k);
                if (AiAssistant.PROV_GEMINI.equals(aiProvider)) {
                    ed.remove(SecureKeyStore.LEGACY_GEMINI_KEY);
                }
            }
            String m = aiModelInput.getText().toString().trim();
            if (m.isEmpty()) ed.remove("ai_model_" + aiProvider);
            else ed.putString("ai_model_" + aiProvider, m);
            if (meta.isLocal) {
                String u = aiLocalUrlInput.getText().toString().trim();
                aiLocalUrl = u.isEmpty() ? "http://192.168.1.100:11434/v1/chat/completions" : u;
                ed.putString("ai_local_url", aiLocalUrl);
            }
            ed.apply();
            aiKeyInput.setText("");
            if (aiTestStatusText != null) aiTestStatusText.setVisibility(View.GONE);
            refreshAiSettingsUi();
            UiKit.haptic(this, hapticsEnabled, true);
            toast(k.isEmpty() && hadSavedKey
                    ? (meta.label + " settings saved (existing key kept)")
                    : (meta.label + " settings saved"));
        });
        LinearLayout.LayoutParams skLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        skLp.leftMargin = dp(8);
        keyRow.addView(saveKey, skLp);
        aiCard.addView(keyRow);

        LinearLayout aiKeyActionRow = new LinearLayout(this);
        aiKeyActionRow.setOrientation(LinearLayout.HORIZONTAL);
        aiKeyActionRow.setPadding(0, dp(8), 0, 0);

        aiTestKeyBtn = pillButton("Test Key", colors.surfaceHigh, colors.onSurface, 13, 8);
        aiTestKeyBtn.setGravity(Gravity.CENTER);
        aiTestKeyBtn.setOnClickListener(v -> runAiKeyTest());
        aiKeyActionRow.addView(aiTestKeyBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));

        aiClearKeyBtn = pillButton("Clear Key", colors.errorContainer, colors.error, 13, 8);
        aiClearKeyBtn.setGravity(Gravity.CENTER);
        aiClearKeyBtn.setOnClickListener(v -> confirmClearAiKey());
        LinearLayout.LayoutParams ckLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        ckLp.leftMargin = dp(8);
        aiKeyActionRow.addView(aiClearKeyBtn, ckLp);
        aiCard.addView(aiKeyActionRow);

        aiTestStatusText = new TextView(this);
        aiTestStatusText.setTextSize(12f);
        aiTestStatusText.setTypeface(UiKit.sansMedium());
        aiTestStatusText.setPadding(dp(4), dp(6), dp(4), 0);
        aiTestStatusText.setVisibility(View.GONE);
        aiCard.addView(aiTestStatusText);

        refreshAiSettingsUi();

        TextView openAiBtn = pillButton("Open AI Assistant", colors.secondaryContainer, colors.onSecondaryContainer, 14, 10);
        openAiBtn.setGravity(Gravity.CENTER);
        openAiBtn.setOnClickListener(v -> openAiVoice(false));
        LinearLayout.LayoutParams oaLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        oaLp.topMargin = dp(10);
        aiCard.addView(openAiBtn, oaLp);
        box.addView(aiCard);

        LinearLayout wakeSimpleCard = new LinearLayout(this);
        wakeSimpleCard.setOrientation(LinearLayout.HORIZONTAL);
        wakeSimpleCard.setGravity(Gravity.CENTER_VERTICAL);
        wakeSimpleCard.setBackground(UiKit.shapeRadii(this, colors.surfaceLow, 6, 6));
        wakeSimpleCard.setPadding(dp(14), dp(10), dp(12), dp(10));
        LinearLayout wsBox = new LinearLayout(this);
        wsBox.setOrientation(LinearLayout.VERTICAL);
        TextView wsLbl = new TextView(this);
        wsLbl.setText("Always-on Rox (Simple Mode)");
        wsLbl.setTextColor(colors.onSurface);
        wsLbl.setTextSize(14f);
        wsLbl.setTypeface(UiKit.sansMedium());
        TextView wsDesc = new TextView(this);
        wsDesc.setText("\"Hey Rox\" / \"Oye Rox\" while app is open");
        wsDesc.setTextColor(colors.onSurfaceVariant);
        wsDesc.setTextSize(11.5f);
        wsBox.addView(wsLbl);
        wsBox.addView(wsDesc);
        wakeSimpleCard.addView(wsBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch wsSw = new Switch(this);
        RoxTheme.styleSwitch(wsSw);
        wsSw.setChecked(wakeEnabledSimple);
        wsSw.setOnCheckedChangeListener((b, c) -> {
            wakeEnabledSimple = c;
            prefs.edit().putBoolean("wake_simple", c).apply();
            if (c) audioPermAsked = false;
            syncWakeWord();
            UiKit.haptic(this, hapticsEnabled, false);
        });
        wakeSimpleCard.addView(wsSw);
        LinearLayout.LayoutParams wksLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wksLp.topMargin = dp(2);
        box.addView(wakeSimpleCard, wksLp);

        LinearLayout wakeCard = new LinearLayout(this);
        wakeCard.setOrientation(LinearLayout.HORIZONTAL);
        wakeCard.setGravity(Gravity.CENTER_VERTICAL);
        wakeCard.setBackground(UiKit.shapeRadii(this, colors.surfaceLow, 6, 6));
        wakeCard.setPadding(dp(14), dp(10), dp(12), dp(10));
        LinearLayout wfBox = new LinearLayout(this);
        wfBox.setOrientation(LinearLayout.VERTICAL);
        TextView wfLbl = new TextView(this);
        wfLbl.setText("Always-on Rox (Full Mode)");
        wfLbl.setTextColor(colors.onSurface);
        wfLbl.setTextSize(14f);
        wfLbl.setTypeface(UiKit.sansMedium());
        TextView wfDesc = new TextView(this);
        wfDesc.setText("\"Hey Rox\" / \"Oye Rox\" while app is open");
        wfDesc.setTextColor(colors.onSurfaceVariant);
        wfDesc.setTextSize(11.5f);
        wfBox.addView(wfLbl);
        wfBox.addView(wfDesc);
        wakeCard.addView(wfBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch wfSw = new Switch(this);
        RoxTheme.styleSwitch(wfSw);
        wfSw.setChecked(wakeEnabledFull);
        wfSw.setOnCheckedChangeListener((b, c) -> {
            wakeEnabledFull = c;
            prefs.edit().putBoolean("wake_full", c).apply();
            if (c) audioPermAsked = false;
            syncWakeWord();
            UiKit.haptic(this, hapticsEnabled, false);
        });
        wakeCard.addView(wfSw);
        LinearLayout.LayoutParams wkLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wkLp.topMargin = dp(2);
        box.addView(wakeCard, wkLp);

        LinearLayout ttsCard = new LinearLayout(this);
        ttsCard.setOrientation(LinearLayout.HORIZONTAL);
        ttsCard.setGravity(Gravity.CENTER_VERTICAL);
        ttsCard.setBackground(UiKit.shapeRadii(this, colors.surfaceLow, 6, 20));
        ttsCard.setPadding(dp(14), dp(10), dp(12), dp(10));
        TextView ttsLbl = new TextView(this);
        ttsLbl.setText("Speak AI replies aloud");
        ttsLbl.setTextColor(colors.onSurface);
        ttsLbl.setTextSize(14f);
        ttsLbl.setTypeface(UiKit.sansMedium());
        ttsCard.addView(ttsLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch ttsSw = new Switch(this);
        RoxTheme.styleSwitch(ttsSw);
        ttsSw.setChecked(aiTtsEnabled);
        ttsSw.setOnCheckedChangeListener((b, c) -> {
            aiTtsEnabled = c;
            prefs.edit().putBoolean("ai_tts", c).apply();
            if (!c && tts != null) try { tts.stop(); } catch (Exception ignored) {}
        });
        ttsCard.addView(ttsSw);
        LinearLayout.LayoutParams ttsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ttsLp.topMargin = dp(2);
        box.addView(ttsCard, ttsLp);
        return box;
    }

    private void refreshMoreRows() {
        if (moreAiSubView != null) {
            AiAssistant.ProviderMeta meta = AiAssistant.metaFor(aiProvider);
            AiAssistant.Config cfg = currentAiConfig();
            moreAiSubView.setText(cfg.isReady()
                    ? (meta.shortLabel + " ready · wake & spoken replies")
                    : "Instant offline mode · wake & TTS");
        }
        if (moreSetupSubView != null) {
            moreSetupSubView.setText("Connection, quick input & simple mode");
        }
        boolean apkOut = AppUpdateChecker.isTvOutdated(connectedTvVersion, bundledTvVersion);
        boolean tvdOut = AppUpdateChecker.isTvdOutdated(connectedTvdVersion, bundledTvdVersion);
        boolean upd = apkOut || tvdOut;
        if (moreAdvancedSubView != null) {
            if (upd) {
                moreAdvancedSubView.setText(apkOut
                        ? ("TV update v" + bundledTvVersion + " ready · scanner & undo")
                        : ("Daemon update v" + bundledTvdVersion + " ready · scanner & undo"));
            } else {
                moreAdvancedSubView.setText("Appearance, shortcuts, health & diagnostics");
            }
        }
        if (moreAdvancedBadgeView != null) {
            moreAdvancedBadgeView.setText(upd ? "Update" : "Open");
            moreAdvancedBadgeView.setBackground(UiKit.ripple(this,
                    upd ? colors.primary : colors.primaryContainer, 99, colors.ripple));
            moreAdvancedBadgeView.setTextColor(upd ? colors.onPrimary : colors.onPrimaryContainer);
        }
    }

    // ------------------------------------------------------------ M3 Expressive Navigation Bar (FIXED!)

    private LinearLayout buildNavigationBar() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        if (!colors.glass) container.setBackgroundColor(colors.surfaceLow);

        navBarRow = new LinearLayout(this);
        navBarRow.setOrientation(LinearLayout.HORIZONTAL);
        navBarRow.setPadding(dp(8), dp(10), dp(8), dp(12));
        LinearLayout row = navBarRow;

        addTab(row, TAB_REMOTE, UiKit.IconView.REMOTE, "Remote");
        addTab(row, TAB_APPS, UiKit.IconView.APPS, "Apps");
        addTab(row, TAB_PHOTOS, UiKit.IconView.PHOTOS, "Photos");
        addTab(row, TAB_MORE, UiKit.IconView.MORE, "More");

        LinearLayout.LayoutParams nav = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(76));
        if (colors.glass) {
            nav.setMargins(dp(14), dp(6), dp(14), dp(8));
            row.setBackground(UiKit.shape(this, colors.surfaceContainer, 99));
            row.setElevation(dp(3));
        }
        container.addView(row, nav);
        return container;
    }

    private void addTab(LinearLayout bar, String id, String iconName, String labelText) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.CENTER);
        item.setClickable(true);
        item.setFocusable(true);

        // Authentic Material 3 active indicator pill (64dp × 32dp, radius 16dp)
        FrameLayout pill = new FrameLayout(this);
        if (colors.glass) pill.setDuplicateParentStateEnabled(true);
        UiKit.IconView iv = new UiKit.IconView(this, iconName, colors.onSurfaceVariant);
        pill.addView(iv, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
        item.addView(pill, new LinearLayout.LayoutParams(dp(64), dp(32)));

        TextView tv = new TextView(this);
        tv.setText(labelText);
        tv.setTextSize(12);
        tv.setSingleLine(true);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(UiKit.sansMedium());
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tvLp.topMargin = dp(4);
        item.addView(tv, tvLp);

        item.setOnClickListener(v -> {
            UiKit.haptic(this, hapticsEnabled, false);
            selectTab(id);
        });
        if (colors.glass) UiKit.attachExpressivePress(item);
        bar.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        tabButtons.add(new TabButton(id, pill, iv, tv));
    }

    private void selectTab(String tab) {
        boolean changed = !tab.equals(currentTab);
        currentTab = tab;
        prefs.edit().putString("tab", tab).apply();
        remoteTab.setVisibility(TAB_REMOTE.equals(tab) ? View.VISIBLE : View.GONE);
        appsTab.setVisibility(TAB_APPS.equals(tab) ? View.VISIBLE : View.GONE);
        photosTab.setVisibility(TAB_PHOTOS.equals(tab) ? View.VISIBLE : View.GONE);
        moreTab.setVisibility(TAB_MORE.equals(tab) ? View.VISIBLE : View.GONE);

        if (changed) {
            View active = TAB_REMOTE.equals(tab) ? remoteTab
                    : TAB_APPS.equals(tab) ? appsTab
                    : TAB_PHOTOS.equals(tab) ? photosTab : moreTab;
            UiKit.jellyEnter(active, 0, 12f);
        }

        for (TabButton tb : tabButtons) {
            boolean on = tb.id.equals(tab);
            tb.pill.setBackground(on ? UiKit.shape(this, colors.indicator, 99) : null);
            tb.icon.setTint(on ? colors.onIndicator : colors.onSurfaceVariant);
            tb.label.setSelected(on);
            tb.label.setTextColor(on ? colors.onSurface : colors.onSurfaceVariant);
            if (on && changed) {
                UiKit.jellyPop(tb.pill, 0.58f, 0.82f, 400);
                UiKit.jellyHop(tb.icon, 4f);
            }
        }
        main.removeCallbacks(remotePoll);
        main.removeCallbacks(nowPoll);
        if (!TAB_REMOTE.equals(tab)) {
            if (brightnessControl != null) brightnessControl.onPauseOrTabExit();
            if (splitPillRow != null) {
                splitPillSide = splitPillRow.selectedSide();
                splitPillRow.settle();
            }
        }
        if (!simpleMode && !api.getToken().isEmpty()) {
            if (TAB_REMOTE.equals(tab)) {
                checkRemote();
                loadNowPlaying();
                if (brightnessControl != null) brightnessControl.refreshIfStale();
            } else if (TAB_PHOTOS.equals(tab)) {
                tvDisplay.refresh();
            } else if (TAB_MORE.equals(tab)) {
                loadHealth();
            }
        }
    }

    private void setSimpleMode(boolean on) {
        simpleMode = on;
        prefs.edit().putBoolean("simple_mode", on).apply();
        if (simpleSwitch != null && simpleSwitch.isChecked() != on) {
            suppressSimpleSwitch = true;
            simpleSwitch.setChecked(on);
            suppressSimpleSwitch = false;
        }
        UiKit.haptic(this, hapticsEnabled, true);
        if (!api.getToken().isEmpty()) {
            showAppShell();
            if (on) {
                main.removeCallbacks(remotePoll);
                loadNowPlaying();
                UiKit.jellyEnter(simpleScreen, 0, 14f);
            } else {
                selectTab(currentTab);
                UiKit.jellyEnter(appShell, 0, 12f);
            }
            syncWakeWord();
        }
    }

    private void showPairScreen() {
        pairScreen.setVisibility(View.VISIBLE);
        appShell.setVisibility(View.GONE);
        simpleScreen.setVisibility(View.GONE);
        navContainer.setVisibility(View.GONE);
        cctvQuickBtn.setVisibility(View.GONE);
        if (aiQuickBtn != null) aiQuickBtn.setVisibility(View.GONE);
        refreshBtn.setVisibility(View.GONE);
        if (powerQuickBtn != null) powerQuickBtn.setVisibility(View.GONE);
        if (simpleWakeBadge != null) simpleWakeBadge.setVisibility(View.GONE);
        simpleExitBtn.setVisibility(View.GONE);
        if (imeBar != null) imeBar.setVisibility(View.GONE);
        statusDot.setTextColor(colors.warningFg);
        statusText.setText("Not paired");
        pairIpInput.setText(api.getHost());
    }

    private void showAppShell() {
        pairScreen.setVisibility(View.GONE);
        if (powerQuickBtn != null) powerQuickBtn.setVisibility(View.VISIBLE);
        if (simpleMode) {
            appShell.setVisibility(View.GONE);
            navContainer.setVisibility(View.GONE);
            simpleScreen.setVisibility(View.VISIBLE);
            cctvQuickBtn.setVisibility(View.GONE);
            if (aiQuickBtn != null) aiQuickBtn.setVisibility(View.GONE);
            refreshBtn.setVisibility(View.GONE);
            if (simpleWakeBadge != null) simpleWakeBadge.setVisibility(View.VISIBLE);
            simpleExitBtn.setVisibility(View.VISIBLE);
        } else {
            simpleScreen.setVisibility(View.GONE);
            if (simpleWakeBadge != null) simpleWakeBadge.setVisibility(View.GONE);
            simpleExitBtn.setVisibility(View.GONE);
            appShell.setVisibility(View.VISIBLE);
            navContainer.setVisibility(View.VISIBLE);
            cctvQuickBtn.setVisibility(View.VISIBLE);
            if (aiQuickBtn != null) aiQuickBtn.setVisibility(View.VISIBLE);
            refreshBtn.setVisibility(View.VISIBLE);
        }
        if (connIpText != null) connIpText.setText("Living Room TV · " + api.getHost() + ":" + TvApi.PORT);
        refreshMoreRows();
        applyBottomInsets();
    }

    // ------------------------------------------------------------ pairing & discovery

    private void autoDiscover(EditText target, TextView button) {
        button.setEnabled(false);
        button.setText("Scanning…");
        String pref = TvApi.cleanHost(target.getText().toString());
        safeNetExec(() -> {
            String found = TvApi.discoverTv(this, pref);
            main.post(() -> {
                button.setEnabled(true);
                button.setText("Find TV");
                if (found != null) {
                    target.setText(found);
                    toast("Found TV at " + found);
                } else {
                    toast("No TV found on this Wi-Fi");
                }
            });
        });
    }

    private void autoDiscoverSettings(TextView button) {
        button.setEnabled(false);
        button.setText("Scanning…");
        safeNetExec(() -> {
            String found = TvApi.discoverTv(this, api.getHost());
            main.post(() -> {
                button.setEnabled(true);
                button.setText("Find TV");
                if (found != null) {
                    updateTvIp(found);
                    toast("Connected to TV at " + found);
                } else {
                    toast("No TV found on this Wi-Fi");
                }
            });
        });
    }

    private void updateTvIp(String newIp) {
        String clean = TvApi.cleanHost(newIp);
        api.setHost(clean);
        prefs.edit().putString("tv_ip", clean).apply();
        if (connIpText != null) connIpText.setText("Living Room TV · " + clean + ":" + TvApi.PORT);
        refreshMoreRows();
        bannerCache.evictAll();
        safeFastExec(api::warmFast);
        loadState();
    }

    private void showChangeIpDialog() {
        EditText et = new EditText(this);
        et.setText(api.getHost());
        et.setSingleLine(true);
        et.setPadding(dp(18), dp(14), dp(18), dp(14));
        RoxTheme.alert(MainActivity.this)
                .setTitle("TV IP Address")
                .setView(et)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (d, w) -> updateTvIp(et.getText().toString()))
                .show();
    }

    private void startPairing() {
        if (pairingBusy) return;
        String ip = TvApi.cleanHost(pairIpInput.getText().toString());
        api.setHost(ip);
        prefs.edit().putString("tv_ip", ip).apply();

        pairingBusy = true;
        pairBtn.setEnabled(false);
        pairBtn.setAlpha(0.6f);
        pairWaitText.setVisibility(View.VISIBLE);

        safeNetExec(() -> {
            TvApi.ApiResponse r = api.pair();
            if (!r.isOk()) {
                main.post(() -> finishPairingError(r.message()));
                return;
            }
            String reqId = r.json.optString("id");
            for (int i = 0; i < 45; i++) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    return;
                }
                TvApi.ApiResponse st = api.pairStatus(reqId);
                if (st.json != null && st.json.optBoolean("waiting", false)) continue;
                if (st.isOk() && st.json.has("token")) {
                    String tok = st.json.optString("token");
                    main.post(() -> {
                        pairingBusy = false;
                        pairBtn.setEnabled(true);
                        pairBtn.setAlpha(1f);
                        pairWaitText.setVisibility(View.GONE);
                        api.setToken(tok);
                        rotatePairRecordId();
                        SecureKeyStore.putSecret(prefs, "token", tok);
                        safeFastExec(api::warmFast);
                        UiKit.haptic(this, hapticsEnabled, true);
                        toast("Paired with TV");
                        showAppShell();
                        selectTab(currentTab);
                        loadState();
                    });
                    return;
                }
                main.post(() -> finishPairingError(st.message()));
                return;
            }
            main.post(() -> finishPairingError("Nobody answered on the TV"));
        });
    }

    private void finishPairingError(String msg) {
        pairingBusy = false;
        pairBtn.setEnabled(true);
        pairBtn.setAlpha(1f);
        pairWaitText.setVisibility(View.GONE);
        toast(msg);
    }

    private void forgetLocal() {
        main.removeCallbacks(remotePoll);
        main.removeCallbacks(nowPoll);
        main.removeCallbacks(imePoll);
        main.removeCallbacks(volFlushRunnable);
        if (brightnessControl != null) brightnessControl.clearPeer();
        splitPillSide = SplitPillState.SIDE_VOLUME;
        splitPillPeer = "";
        pairRecordId = "";
        pairRecordBinding = "";
        prefs.edit().remove("pair_record_id").apply();
        imeActive = false;
        imeDismissed = false;
        imeFalseStreak = 0;
        fastwayActive = false;
        fastwayActiveSinceMs = 0L;
        fastwayForceDpad = false;
        simpleForceDpad = false;
        while (aiHistory.length() > 0) aiHistory.remove(0);
        if (learnedStore != null) learnedStore.pruneTvSpecific();
        refreshLearnedCardSub();
        if (wakeEngine != null) wakeEngine.stop();
        if (rootAura != null) rootAura.setState(RoxAuraView.HIDDEN);
        if (fullNowCard != null) fullNowCard.pauseAnimations();
        if (simpleNowCard != null) simpleNowCard.pauseAnimations();
        stopInlineMic();
        channelBuf.setLength(0);
        updateChannelPreviews();
        applyPadMode();
        applySimplePadMode();
        api.setToken("");
        safeFastExec(api::closeFast);
        SecureKeyStore.removeSecret(prefs, "token");
        bannerCache.evictAll();
        synchronized (this) {
            keyQueue.clear();
            pendingClicks.clear();
            pendingDx = 0; pendingDy = 0; pendingW = 0;
        }
        showPairScreen();
    }

    private void doUnpair() {
        safeNetExec(() -> {
            api.unpair();
            main.post(() -> {
                toast("Unpaired");
                forgetLocal();
            });
        });
    }

    // ------------------------------------------------------------ state & rendering

    private static String sanitizeQuickLabel(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "HDMI";
        return s.length() > 5 ? s.substring(0, 5) : s;
    }

    private String simpleQuickLabel() {
        return "CCTV".equalsIgnoreCase(quickInputLabel) && quickInputName.contains("NVR")
                ? "CCTV (NVR)" : quickInputLabel;
    }

    private void applyQuickToggleUi() {
        if (quickToggleIconView != null) {
            quickToggleIconView.setIconAndTint(quickInputIcon, colors.onTertiaryContainer);
        }
        if (quickToggleLabelView != null) {
            quickToggleLabelView.setText(quickInputLabel);
        }
        if (simpleQuickIconView != null) {
            simpleQuickIconView.setIconAndTint(quickInputIcon, colors.onTertiaryContainer);
        }
        if (simpleQuickLabelView != null) {
            simpleQuickLabelView.setText(simpleQuickLabel());
        }
        if (quickToggleSummaryView != null) {
            quickToggleSummaryView.setText(quickInputLabel + " · " + quickInputName);
        }
    }

    private void showQuickToggleDialog() {
        UiKit.haptic(this, hapticsEnabled, false);
        Dialog d = new Dialog(this, RoxTheme.fullscreenTheme(this));
        RoxTheme.applyBars(d.getWindow(), colors);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(colors.scrim);
        scrim.setPadding(dp(12), dp(12), dp(12), Math.max(dp(20), lastInsetBottom + dp(10)));
        scrim.setOnClickListener(v -> d.dismiss());

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(UiKit.shape(this, colors.surfaceLow, 28));
        sheet.setPadding(dp(18), dp(18), dp(18), dp(18));
        sheet.setClickable(true);

        final String[] selInput = {quickInputName};
        final String[] selIcon = {quickInputIcon};

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("Quick HDMI Toggle");
        title.setTextColor(colors.onSurface);
        title.setTextSize(19.5f);
        title.setTypeface(UiKit.sansBold());
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Live preview pill
        LinearLayout preview = new LinearLayout(this);
        preview.setOrientation(LinearLayout.HORIZONTAL);
        preview.setGravity(Gravity.CENTER_VERTICAL);
        preview.setBackground(UiKit.shape(this, colors.tertiaryContainer, 99));
        preview.setPadding(dp(11), dp(7), dp(12), dp(7));
        UiKit.IconView pvIcon = new UiKit.IconView(this, selIcon[0], colors.onTertiaryContainer);
        preview.addView(pvIcon, new LinearLayout.LayoutParams(dp(16), dp(16)));
        TextView pvLbl = new TextView(this);
        pvLbl.setText(quickInputLabel);
        pvLbl.setTextColor(colors.onTertiaryContainer);
        pvLbl.setTextSize(12.5f);
        pvLbl.setTypeface(UiKit.sansBold());
        pvLbl.setPadding(dp(6), 0, 0, 0);
        preview.addView(pvLbl);
        head.addView(preview);
        sheet.addView(head);

        // Name input (strictly max 5 chars)
        TextView nameHdr = sectionLabel("NAME (MAX 5 LETTERS)");
        nameHdr.setPadding(dp(2), dp(14), 0, dp(6));
        sheet.addView(nameHdr);
        EditText nameEt = new EditText(this);
        nameEt.setText(quickInputLabel);
        nameEt.setHint("CCTV, PS5, PC…");
        nameEt.setHintTextColor(colors.onSurfaceMuted);
        nameEt.setTextColor(colors.onSurface);
        nameEt.setTextSize(15);
        nameEt.setSingleLine(true);
        nameEt.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
        nameEt.setBackground(UiKit.outlined(this, colors.surfaceContainer, 16, colors.outlineVariant, 1));
        nameEt.setPadding(dp(14), dp(11), dp(14), dp(11));
        nameEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                pvLbl.setText(sanitizeQuickLabel(s.toString()));
            }
        });
        sheet.addView(nameEt, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // HDMI input picker (live cachedInputs + fallback defaults)
        TextView inHdr = sectionLabel("HDMI / TV INPUT");
        inHdr.setPadding(dp(2), dp(14), 0, dp(6));
        sheet.addView(inHdr);
        List<String> inputOpts = new ArrayList<>();
        if (cachedInputs != null) {
            for (int i = 0; i < cachedInputs.length(); i++) {
                JSONObject o = cachedInputs.optJSONObject(i);
                if (o != null) {
                    String lbl = o.optString("label", "").trim();
                    if (!lbl.isEmpty() && !inputOpts.contains(lbl)) inputOpts.add(lbl);
                }
            }
        }
        for (String def : new String[]{"HDMI 1", "HDMI 2", "HDMI 3", "CCTV Viewer (NVR)", "AV"}) {
            if (!inputOpts.contains(def)) inputOpts.add(def);
        }
        if (!selInput[0].isEmpty() && !inputOpts.contains(selInput[0])) inputOpts.add(0, selInput[0]);

        HorizontalScrollView inHsv = new HorizontalScrollView(this);
        inHsv.setHorizontalScrollBarEnabled(false);
        LinearLayout inRow = new LinearLayout(this);
        inRow.setOrientation(LinearLayout.HORIZONTAL);
        List<TextView> inChips = new ArrayList<>();
        Runnable restyleInputs = () -> {
            for (TextView tv : inChips) {
                boolean active = tv.getText().toString().equals(selInput[0]);
                tv.setBackground(UiKit.ripple(this, active ? colors.primaryContainer : colors.surfaceHigh, 99, colors.ripple));
                tv.setTextColor(active ? colors.onPrimaryContainer : colors.onSurface);
            }
        };
        for (int i = 0; i < inputOpts.size(); i++) {
            final String opt = inputOpts.get(i);
            TextView chip = pillButton(opt, colors.surfaceHigh, colors.onSurface, 13, 9);
            chip.setTextSize(13);
            chip.setOnClickListener(v -> {
                selInput[0] = opt;
                restyleInputs.run();
                UiKit.haptic(this, hapticsEnabled, false);
            });
            inChips.add(chip);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.leftMargin = dp(7);
            inRow.addView(chip, lp);
        }
        restyleInputs.run();
        inHsv.addView(inRow);
        sheet.addView(inHsv);

        // Logo icon picker (6 clean hardware icons)
        TextView icHdr = sectionLabel("TOGGLE LOGO");
        icHdr.setPadding(dp(2), dp(14), 0, dp(6));
        sheet.addView(icHdr);
        String[] iconIds = {
            UiKit.IconView.CCTV, UiKit.IconView.HDMI, UiKit.IconView.GAME,
            UiKit.IconView.BOX, UiKit.IconView.PC, UiKit.IconView.PLAY
        };
        String[] iconNames = {"Cam", "HDMI", "Game", "Box", "PC", "Play"};
        LinearLayout icRow = new LinearLayout(this);
        icRow.setOrientation(LinearLayout.HORIZONTAL);
        List<LinearLayout> icCards = new ArrayList<>();
        List<UiKit.IconView> icViews = new ArrayList<>();
        List<TextView> icLabels = new ArrayList<>();
        Runnable restyleIcons = () -> {
            for (int i = 0; i < iconIds.length; i++) {
                boolean active = iconIds[i].equals(selIcon[0]);
                icCards.get(i).setBackground(UiKit.ripple(this, active ? colors.primaryContainer : colors.surfaceContainer, 16, colors.ripple));
                icViews.get(i).setTint(active ? colors.onPrimaryContainer : colors.onSurfaceVariant);
                icLabels.get(i).setTextColor(active ? colors.onPrimaryContainer : colors.onSurfaceVariant);
            }
            pvIcon.setIconAndTint(selIcon[0], colors.onTertiaryContainer);
        };
        for (int i = 0; i < iconIds.length; i++) {
            final String iid = iconIds[i];
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(0, dp(10), 0, dp(8));
            UiKit.IconView iv = new UiKit.IconView(this, iid, colors.onSurfaceVariant);
            cell.addView(iv, new LinearLayout.LayoutParams(dp(22), dp(22)));
            TextView lbl = new TextView(this);
            lbl.setText(iconNames[i]);
            lbl.setTextSize(10.5f);
            lbl.setTypeface(UiKit.sansMedium());
            lbl.setPadding(0, dp(4), 0, 0);
            cell.addView(lbl);
            cell.setOnClickListener(v -> {
                selIcon[0] = iid;
                restyleIcons.run();
                UiKit.jellyPop(pvIcon, 0.80f, 0.80f, 260);
                UiKit.haptic(this, hapticsEnabled, false);
            });
            icCards.add(cell);
            icViews.add(iv);
            icLabels.add(lbl);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) clp.leftMargin = dp(6);
            icRow.addView(cell, clp);
        }
        restyleIcons.run();
        sheet.addView(icRow);

        // Save / Cancel row
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, dp(16), 0, 0);
        TextView cancel = pillButton("Cancel", colors.surfaceHigh, colors.onSurface, 14, 12);
        cancel.setGravity(Gravity.CENTER);
        cancel.setOnClickListener(v -> d.dismiss());
        TextView save = pillButton("Save", colors.primary, colors.onPrimary, 14, 12);
        save.setGravity(Gravity.CENTER);
        save.setOnClickListener(v -> {
            quickInputLabel = sanitizeQuickLabel(nameEt.getText().toString());
            quickInputName = selInput[0];
            quickInputIcon = selIcon[0];
            prefs.edit()
                    .putString("quick_input_label", quickInputLabel)
                    .putString("quick_input_name", quickInputName)
                    .putString("quick_input_icon", quickInputIcon)
                    .apply();
            applyQuickToggleUi();
            if (cctvQuickBtn != null) UiKit.jellyPop(cctvQuickBtn, 0.88f, 0.88f, 300);
            UiKit.haptic(this, hapticsEnabled, true);
            d.dismiss();
            toast("Quick toggle set to " + quickInputLabel + " (" + quickInputName + ")");
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.rightMargin = dp(8);
        actions.addView(cancel, cLp);
        actions.addView(save, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f));
        sheet.addView(actions);

        scrim.addView(sheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        d.setContentView(scrim);
        d.show();
        UiKit.jellyEnter(sheet, 0, 28f);
    }

    private void openCctv() {
        UiKit.haptic(this, hapticsEnabled, true);
        final String targetInput = quickInputName;
        final String targetLabel = quickInputLabel;
        safeNetExec(() -> {
            TvApi.ApiResponse r = api.openInput(targetInput);
            if (!r.isOk() && "CCTV Viewer (NVR)".equalsIgnoreCase(targetInput)) {
                r = api.openInput("HDMI 3");
            }
            final TvApi.ApiResponse res = r;
            main.post(() -> toast(res.isOk() ? "Opening " + targetLabel : res.message()));
        });
    }

    private void loadState() {
        if (!simpleMode && TAB_PHOTOS.equals(currentTab)) tvDisplay.refresh();
        safeNetExec(() -> {
            TvApi.ApiResponse r = api.state();
            diagnostics.log.event(r.isOk() ? "TV state loaded" : "TV state failed: " + r.code);
            main.post(() -> {
                if (destroyed || isFinishing() || isDestroyed()) return;
                if (r.isUnauth()) {
                    forgetLocal();
                    return;
                }
                if (!r.isOk()) {
                    statusDot.setTextColor(colors.error);
                    statusText.setText("Offline");
                    return;
                }
                statusDot.setTextColor(colors.green);
                statusText.setText("Connected");
                cachedApps = r.json.optJSONArray("apps") != null ? r.json.optJSONArray("apps") : new JSONArray();
                cachedInputs = r.json.optJSONArray("inputs") != null ? r.json.optJSONArray("inputs") : new JSONArray();
                cachedPhotos = r.json.optJSONArray("photos") != null ? r.json.optJSONArray("photos") : new JSONArray();
                for (int i = 0; i < cachedInputs.length(); i++) {
                    JSONObject it = cachedInputs.optJSONObject(i);
                    if (it != null && UiKit.isHdmi3(it.optString("label"))) {
                        cctvRawInputName = it.optString("label");
                        break;
                    }
                }
                int maxPhotos = r.json.optInt("maxPhotos", 20);
                photosSub.setText(cachedPhotos.length() + " / " + maxPhotos
                        + " photos on TV. Tap any photo to show, re-frame, replace, or remove it.");
                renderInputs();
                renderApps();
                renderPhotos();
                if (connIpText != null) connIpText.setText("Living Room TV · " + api.getHost() + ":" + TvApi.PORT);
                connectedTvVersion = r.json.optString("version", "");
                connectedTvdVersion = r.json.optString("tvdVersion", "");
                diagnostics.log.versions(connectedTvVersion, connectedTvdVersion);
                refreshTvUpdateCard();
                refreshMoreRows();
            });
        });
    }

    private void renderInputs() {
        inputsRow.removeAllViews();
        for (int i = 0; i < cachedInputs.length(); i++) {
            JSONObject it = cachedInputs.optJSONObject(i);
            if (it == null) continue;
            String rawLabel = it.optString("label");
            String displayLabel = UiKit.formatInputLabel(rawLabel);
            boolean isCctv = UiKit.isHdmi3(rawLabel);
            boolean conn = it.optBoolean("connected", false);

            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            int bg = isCctv ? colors.tertiaryContainer : (conn ? colors.primaryContainer : colors.surfaceContainer);
            int fg = isCctv ? colors.onTertiaryContainer : (conn ? colors.onPrimaryContainer : colors.onSurfaceVariant);
            chip.setBackground(UiKit.ripple(this, bg, 14, colors.ripple));
            chip.setMinimumHeight(dp(48));
            chip.setPadding(dp(14), dp(10), dp(15), dp(10));
            if (isCctv) {
                UiKit.IconView cam = new UiKit.IconView(this, UiKit.IconView.CCTV, fg);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(16), dp(16));
                ilp.rightMargin = dp(6);
                chip.addView(cam, ilp);
            }
            TextView tv = new TextView(this);
            tv.setText((conn && !isCctv ? "● " : "") + displayLabel);
            tv.setTextSize(13.5f);
            tv.setTextColor(fg);
            tv.setTypeface(UiKit.sansMedium());
            chip.addView(tv);
            chip.setOnClickListener(v -> {
                UiKit.haptic(this, hapticsEnabled, true);
                safeNetExec(() -> {
                    TvApi.ApiResponse r = api.openInput(rawLabel);
                    main.post(() -> toast(r.isOk() ? "Switching to " + displayLabel : r.message()));
                });
            });
            UiKit.attachExpressivePress(chip);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8);
            inputsRow.addView(chip, lp);
        }
    }

    private TextView emptyMessage(String message) {
        TextView label = new TextView(this);
        label.setText(message);
        label.setTextColor(colors.onSurfaceVariant);
        label.setTextSize(14);
        label.setPadding(dp(16), dp(18), dp(16), dp(18));
        label.setBackground(UiKit.shape(this, colors.surfaceContainer, 16));
        return label;
    }

    private void renderApps() {
        appsGrid.removeAllViews();
        if (cachedApps.length() == 0) appsGrid.addView(emptyMessage("No TV apps to show."));
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int colW = (screenW - dp(16 * 2 + 12)) / 2;
        int bannerH = Math.round(colW * 9f / 16f);

        for (int i = 0; i < cachedApps.length(); i++) {
            JSONObject app = cachedApps.optJSONObject(i);
            if (app == null) continue;
            String pkg = app.optString("pkg");
            String label = app.optString("label");

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(UiKit.ripple(this, colors.surfaceContainer, 20, colors.ripple));
            card.setClipToOutline(true);

            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(colors.surfaceLow);
            card.addView(img, new LinearLayout.LayoutParams(colW, bannerH));
            loadBanner(pkg, img);

            TextView tv = new TextView(this);
            tv.setText(label);
            tv.setTextColor(colors.onSurface);
            tv.setTextSize(13.5f);
            tv.setTypeface(UiKit.sansMedium());
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setPadding(dp(12), dp(9), dp(12), dp(11));
            card.addView(tv);

            card.setOnClickListener(v -> {
                UiKit.haptic(this, hapticsEnabled, true);
                safeNetExec(() -> {
                    TvApi.ApiResponse r = api.openApp(pkg);
                    main.post(() -> toast(r.isOk() ? "Opening " + label : r.message()));
                });
            });
            UiKit.attachExpressivePress(card);

            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = colW;
            glp.setMargins(i % 2 == 0 ? 0 : dp(12), 0, 0, dp(12));
            appsGrid.addView(card, glp);
            if (i < 8 && TAB_APPS.equals(currentTab)) {
                UiKit.jellyEnter(card, i * 28L, 14f);
            }
        }
    }

    private void loadBanner(String pkg, ImageView target) {
        Bitmap cached = bannerCache.get(pkg);
        if (cached != null) {
            target.setImageBitmap(cached);
            return;
        }
        target.setTag(pkg);
        safeNetExec(() -> {
            byte[] data = api.getBytes("/api/banner?pkg=" + TvApi.enc(pkg), 8000);
            if (data == null) return;
            Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (bmp == null) return;
            bannerCache.put(pkg, bmp);
            main.post(() -> {
                if (destroyed || isFinishing() || isDestroyed()) return;
                if (pkg.equals(target.getTag())) target.setImageBitmap(bmp);
            });
        });
    }

    private void renderPhotos() {
        photosGrid.removeAllViews();
        if (cachedPhotos.length() == 0) photosGrid.addView(emptyMessage("No photos yet. Add a TV wallpaper above."));
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int cellW = (screenW - dp(16 * 2 + 12)) / 3;
        int cellH = Math.round(cellW * 9f / 16f);

        for (int idx = cachedPhotos.length() - 1; idx >= 0; idx--) {
            JSONObject p = cachedPhotos.optJSONObject(idx);
            if (p == null) continue;
            String id = p.optString("id");
            int pos = cachedPhotos.length() - 1 - idx;

            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackground(UiKit.shape(this, colors.surfaceContainer, 12));
            iv.setClipToOutline(true);
            loadPhotoThumb(id, iv, false);
            iv.setOnClickListener(v -> showPhotoSheet(id));
            UiKit.attachExpressivePress(iv);

            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = cellW;
            glp.height = cellH;
            glp.setMargins(pos % 3 == 0 ? 0 : dp(6), 0, 0, dp(6));
            photosGrid.addView(iv, glp);
            if (pos < 9 && TAB_PHOTOS.equals(currentTab)) {
                UiKit.jellyEnter(iv, pos * 24L, 10f);
            }
        }
    }

    private void loadPhotoThumb(String id, ImageView target, boolean orig) {
        String key = id + ":" + photoVersion + ":" + orig;
        target.setTag(key);
        safeNetExec(() -> {
            String path = "/api/photo?id=" + TvApi.enc(id) + (orig ? "&orig=1" : "") + "&v=" + photoVersion;
            byte[] data = api.getBytes(path, 12000);
            if (data == null) return;
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = orig ? 1 : 2;
            Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, opt);
            if (bmp == null) return;
            main.post(() -> {
                if (destroyed || isFinishing() || isDestroyed()) return;
                if (key.equals(target.getTag())) target.setImageBitmap(bmp);
            });
        });
    }

    // ------------------------------------------------------------ now playing, volume, health

    private void loadImeState() {
        main.removeCallbacks(imePoll);
        if (api.getToken().isEmpty()) return;
        safeNetExec(() -> {
            TvApi.ApiResponse r = api.imeState();
            main.post(() -> {
                if (r.isUnauth()) {
                    forgetLocal();
                    return;
                }
                if (r.isOk() && r.json != null) {
                    boolean active = r.json.optBoolean("inputActive", false);
                    boolean pw = r.json.optBoolean("password", false);
                    boolean search = r.json.optBoolean("isSearch", false);
                    String hint = r.json.optString("hint", "").trim();
                    boolean isFastway = r.json.optBoolean("isFastway", false);
                    currentFgPkg = r.json.optString("foregroundPkg", "");
                    applyImeState(active, pw, search, hint, isFastway);
                }
                if (!api.getToken().isEmpty()) {
                    main.postDelayed(imePoll, 1500);
                }
            });
        });
    }

    private void applyImeState(boolean active, boolean pw, boolean search, String hint, boolean isFastway) {
        if (imeBar == null) return;
        boolean changedFastway = (isFastway != fastwayActive);
        boolean newlyFastway = isFastway && !fastwayActive;
        fastwayActive = isFastway;
        if (newlyFastway) {
            fastwayActiveSinceMs = SystemClock.elapsedRealtime();
        } else if (!isFastway) {
            fastwayActiveSinceMs = 0L;
            fastwayForceDpad = false;
            simpleForceDpad = false;
            channelBuf.setLength(0);
            updateChannelPreviews();
        }
        boolean imeVisBefore = imeBar.getVisibility() == View.VISIBLE;
        if (changedFastway) {
            applyPadMode();
            applySimplePadMode();
            if (newlyFastway) {
                View hdr = simpleMode ? simpleFwHeader : (padMode == 1 ? remoteFwHeader : null);
                if (hdr != null && hdr.getVisibility() == View.VISIBLE) UiKit.jellyEnter(hdr, 0, 8f);
                View target = simpleMode ? simpleNumpadWrap : (padMode == 1 ? remoteNumpadWrap : null);
                if (target != null && target.getVisibility() == View.VISIBLE) {
                    UiKit.jellyEnter(target, 0, 14f);
                }
                UiKit.haptic(this, hapticsEnabled, false);
            }
        }

        if (active) {
            imeFalseStreak = 0;
            boolean newlyActive = !imeActive;
            boolean pwChanged = newlyActive || (imeIsPassword != pw);
            imeActive = true;
            imeIsPassword = pw;
            imeIsSearch = search;

            String title = pw ? "Password input on TV"
                    : (!hint.isEmpty() ? hint : (search ? "Search on TV" : "Text input on TV"));
            if (!title.contentEquals(imeTitle.getText())) imeTitle.setText(title);
            String desiredHint = pw ? "Enter password…" : (search ? "Speak or type to search…" : "Type on TV…");
            if (kbInput.getHint() == null || !desiredHint.contentEquals(kbInput.getHint())) {
                kbInput.setHint(desiredHint);
            }
            if (pwChanged) {
                kbInput.setInputType(pw
                        ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                        : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
            }

            if (!imeDismissed && imeBar.getVisibility() != View.VISIBLE) {
                imeBar.setVisibility(View.VISIBLE);
                UiKit.jellyEnter(imeBar, 0, 26f);
                if (newlyActive) UiKit.haptic(this, hapticsEnabled, false);
            }
        } else {
            imeFalseStreak++;
            if (imeFalseStreak >= 2 || !kbInput.hasFocus()) {
                imeActive = false;
                imeDismissed = false;
                if (imeBar.getVisibility() == View.VISIBLE && !kbInput.hasFocus()) {
                    imeBar.setVisibility(View.GONE);
                    suppressKbWatcher = true;
                    kbInput.setText("");
                    kbPrev = "";
                    suppressKbWatcher = false;
                }
            }
        }
        boolean imeVisAfter = imeBar.getVisibility() == View.VISIBLE;
        if (imeVisAfter != imeVisBefore) applyBottomInsets();
    }

    // ------------------------------------------------------------ Fastway channel list & favorites

    private synchronized void ensureChannelsLoaded() {
        if (favChannels == null) {
            favChannels = new HashSet<>(prefs.getStringSet("fav_channels", new HashSet<>()));
        }
        if (fastwayChannels != null) return;
        List<TvChannel> list = new ArrayList<>();
        try (InputStream is = getAssets().open("fastway_channels.json")) {
            byte[] buf = new byte[is.available()];
            int off = 0, n;
            while (off < buf.length && (n = is.read(buf, off, buf.length - off)) > 0) off += n;
            JSONArray arr = new JSONArray(new String(buf, 0, off, StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                list.add(new TvChannel(o.optInt("n"), o.optString("name"), o.optString("genre"), false));
            }
        } catch (Exception ignored) {
        }
        try {
            String rawCustom = prefs.getString("custom_channels", "[]");
            JSONArray arr = new JSONArray(rawCustom);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                int num = o.optInt("n", -1);
                if (num <= 0) continue;
                list.removeIf(ch -> ch.num == num);
                list.add(new TvChannel(num, o.optString("name", "Ch " + num), o.optString("genre", "Custom"), true));
            }
        } catch (Exception ignored) {
        }
        Collections.sort(list, (a, b) -> Integer.compare(a.num, b.num));
        fastwayChannels = list;
    }

    private void toggleFavorite(TvChannel ch) {
        String key = String.valueOf(ch.num);
        if (favChannels.contains(key)) favChannels.remove(key);
        else favChannels.add(key);
        prefs.edit().putStringSet("fav_channels", new HashSet<>(favChannels)).apply();
        UiKit.haptic(this, hapticsEnabled, false);
    }

    private void tuneChannel(TvChannel ch) {
        UiKit.haptic(this, hapticsEnabled, true);
        String digits = String.valueOf(ch.num);
        channelBuf.setLength(0);
        channelBuf.append(digits);
        updateChannelPreviews();
        main.removeCallbacks(clearChannelBuf);
        main.postDelayed(clearChannelBuf, 2800);
        final int seq = ++manualTuneSeq;
        for (int i = 0; i < digits.length(); i++) {
            final String d = String.valueOf(digits.charAt(i));
            main.postDelayed(() -> {
                if (seq == manualTuneSeq) enqueueKey(d, 1);
            }, i * 180L);
        }
        main.postDelayed(() -> {
            if (seq == manualTuneSeq) enqueueKey("ok", 1);
        }, digits.length() * 180L + 250L);
        toast("Ch " + ch.num + " · " + ch.name);
    }

    /**
     * Fastway's React Native listenToKeys crashes with "Cannot read property 'name' of undefined"
     * if any digit/OK key arrives before its ~9-12s splash video hands off to the Player route.
     */
    private boolean waitForFastwayPlayerReady(long launchAtMs, boolean justOpened, StringBuilder stepsLog) {
        long deadline = launchAtMs + (justOpened ? 16_000L : 14_500L);
        appendStep(stepsLog, "Waiting for Fastway…");
        setAiStepStatus(stepsLog.toString());
        try {
            if (justOpened) {
                long firstCheck = launchAtMs + 6_000L;
                long waitMs = firstCheck - SystemClock.elapsedRealtime();
                if (waitMs > 0) Thread.sleep(waitMs);
            }
            boolean uiSupported = true;
            while (SystemClock.elapsedRealtime() < deadline) {
                if (uiSupported) {
                    TvApi.ApiResponse ui = api.uiDump();
                    if (!ui.isOk()) {
                        uiSupported = false;
                    } else if (ui.json != null) {
                        String pkg = ui.json.optString("pkg", "").toLowerCase(Locale.US);
                        JSONArray nodes = ui.json.optJSONArray("nodes");
                        if (pkg.contains("fastway") && nodes != null && nodes.length() > 0) {
                            // Give Player route a beat to finish attaching currentChannel ref.
                            Thread.sleep(450);
                            return true;
                        }
                    }
                }
                long rem = deadline - SystemClock.elapsedRealtime();
                if (rem <= 0) break;
                // Without /api/ui support on older TV servers, fall back to a 12.5s splash wait.
                if (!uiSupported && SystemClock.elapsedRealtime() >= launchAtMs + 12_500L) {
                    return true;
                }
                Thread.sleep(Math.min(900L, rem));
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static final class ChRowItem {
        final String header;
        final TvChannel channel;
        ChRowItem(String header) { this.header = header; this.channel = null; }
        ChRowItem(TvChannel ch) { this.header = null; this.channel = ch; }
    }

    private void openChannelList() {
        UiKit.haptic(this, hapticsEnabled, false);
        if (simpleMode) showSimpleChannelListDialog();
        else showChannelListDialog();
    }

    /**
     * Simple Mode channel list: matches the exact chunky, high-contrast Simple Mode aesthetic
     * (giant pill buttons, big bold numbers + names, bright primaryContainer favorite cards,
     * big Speak-to-search mic button, and large Done button — effortless for daily use).
     */
    private void showSimpleChannelListDialog() {
        ensureChannelsLoaded();
        Dialog d = new Dialog(this, RoxTheme.fullscreenTheme(this));
        RoxTheme.applyBars(d.getWindow(), colors);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(RoxTheme.backdrop(colors));
        root.setPadding(dp(16), dp(40), dp(16), Math.max(dp(18), lastInsetBottom + dp(10)));

        // Top bar: bold "Channels" title + big chunky "Done" pill (just like "Full" in Simple Mode)
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Channels");
        title.setTextColor(colors.onSurface);
        title.setTextSize(26);
        title.setTypeface(UiKit.sansBold());
        TextView sub = new TextView(this);
        sub.setText("Tap a channel to watch · ★ stays on top");
        sub.setTextColor(colors.onSurfaceVariant);
        sub.setTextSize(13.5f);
        titleCol.addView(title);
        titleCol.addView(sub);
        head.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView doneBtn = pillButton("Done", colors.surfaceHigh, colors.onSurface, 20, 11);
        doneBtn.setTextSize(16);
        doneBtn.setTypeface(UiKit.sansBold());
        doneBtn.setOnClickListener(v -> d.dismiss());
        head.addView(doneBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
        root.addView(head);

        // Big search bar + chunky Speak (voice filter) button
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);

        EditText search = new EditText(this);
        search.setHint("Find channel or #…");
        search.setHintTextColor(colors.onSurfaceMuted);
        search.setTextColor(colors.onSurface);
        search.setTextSize(17);
        search.setTypeface(UiKit.sansMedium());
        search.setSingleLine(true);
        search.setBackground(UiKit.shape(this, colors.surfaceContainer, 24));
        search.setPadding(dp(18), dp(12), dp(18), dp(12));
        activeSimpleChSearch = search;
        searchRow.addView(search, new LinearLayout.LayoutParams(0, dp(54), 1f));

        LinearLayout speakBtn = new LinearLayout(this);
        speakBtn.setOrientation(LinearLayout.HORIZONTAL);
        speakBtn.setGravity(Gravity.CENTER);
        speakBtn.setBackground(UiKit.ripple(this, colors.primaryContainer, 24, colors.ripple));
        speakBtn.setPadding(dp(15), 0, dp(16), 0);
        speakBtn.addView(new UiKit.IconView(this, UiKit.IconView.MIC, colors.onPrimaryContainer),
                new LinearLayout.LayoutParams(dp(20), dp(20)));
        TextView spLbl = new TextView(this);
        spLbl.setText("Speak");
        spLbl.setTextColor(colors.onPrimaryContainer);
        spLbl.setTextSize(15.5f);
        spLbl.setTypeface(UiKit.sansBold());
        spLbl.setPadding(dp(6), 0, 0, 0);
        speakBtn.addView(spLbl);
        speakBtn.setOnClickListener(v -> {
            UiKit.haptic(this, hapticsEnabled, true);
            try {
                Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault());
                i.putExtra(RecognizerIntent.EXTRA_PROMPT, "Say channel name or number");
                startActivityForResult(i, REQ_VOICE_CHANNEL);
            } catch (Exception e) {
                toast("Voice input not available");
            }
        });
        UiKit.attachExpressivePress(speakBtn);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(54));
        spLp.leftMargin = dp(8);
        searchRow.addView(speakBtn, spLp);

        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = dp(14);
        root.addView(searchRow, srLp);

        // Big, easy-to-read filter pills matching Simple Mode tiles
        final String[][] cats = {
            {"All", "All"},
            {"Favorites", "★ Favs"},
            {"Punjabi", "Punjabi"},
            {"GEC Hindi", "Hindi"},
            {"Movies", "Movies"},
            {"News", "News"},
            {"Devotional", "Devotional"},
        };
        final String[] activeCat = {"All"};
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        List<TextView> chipViews = new ArrayList<>();
        Runnable[] rebuildRef = new Runnable[1];

        for (String[] pair : cats) {
            final String key = pair[0];
            final String lbl = pair[1];
            boolean on = "All".equals(key);
            TextView cv = new TextView(this);
            cv.setText(lbl);
            cv.setTextSize(15.5f);
            cv.setTypeface(UiKit.sansBold());
            cv.setGravity(Gravity.CENTER);
            cv.setPadding(dp(18), dp(11), dp(18), dp(11));
            cv.setBackground(UiKit.ripple(this, on ? colors.primaryContainer : colors.surfaceContainer, 22, colors.ripple));
            cv.setTextColor(on ? colors.onPrimaryContainer : colors.onSurface);
            cv.setOnClickListener(v -> {
                activeCat[0] = key;
                for (int i = 0; i < cats.length; i++) {
                    boolean act = cats[i][0].equals(key);
                    TextView t = chipViews.get(i);
                    t.setBackground(UiKit.ripple(this, act ? colors.primaryContainer : colors.surfaceContainer, 22, colors.ripple));
                    t.setTextColor(act ? colors.onPrimaryContainer : colors.onSurface);
                }
                UiKit.haptic(this, hapticsEnabled, false);
                if (rebuildRef[0] != null) rebuildRef[0].run();
            });
            UiKit.attachExpressivePress(cv);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
            clp.rightMargin = dp(8);
            chipRow.addView(cv, clp);
            chipViews.add(cv);
        }
        hsv.addView(chipRow);
        LinearLayout.LayoutParams hsvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hsvLp.topMargin = dp(12);
        hsvLp.bottomMargin = dp(10);
        root.addView(hsv, hsvLp);

        // Huge high-contrast chunky channel cards (Recycled ListView for instant scrolling)
        final List<ChRowItem> items = new ArrayList<>();
        ListView lv = new ListView(this);
        lv.setDivider(null);
        lv.setDividerHeight(dp(10));
        lv.setVerticalScrollBarEnabled(true);

        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return items.size(); }
            @Override public Object getItem(int pos) { return items.get(pos); }
            @Override public long getItemId(int pos) { return pos; }
            @Override public int getViewTypeCount() { return 2; }
            @Override public int getItemViewType(int pos) { return items.get(pos).header != null ? 0 : 1; }
            @Override public boolean isEnabled(int pos) { return items.get(pos).channel != null; }

            @Override
            public View getView(int pos, View convertView, ViewGroup parent) {
                ChRowItem it = items.get(pos);
                if (it.header != null) {
                    TextView tv = convertView instanceof TextView ? (TextView) convertView : new TextView(MainActivity.this);
                    tv.setText(it.header);
                    tv.setTextColor(colors.onSurfaceVariant);
                    tv.setTextSize(13.5f);
                    tv.setLetterSpacing(0.06f);
                    tv.setTypeface(UiKit.sansBold());
                    tv.setPadding(dp(6), dp(8), dp(6), dp(2));
                    return tv;
                }
                TvChannel ch = it.channel;
                boolean isFav = favChannels.contains(String.valueOf(ch.num));

                LinearLayout row;
                TextView badge, nameTv;
                FrameLayout starWrap;
                UiKit.IconView starIcon;
                if (convertView instanceof LinearLayout && convertView.getTag() instanceof View[]) {
                    row = (LinearLayout) convertView;
                    View[] refs = (View[]) row.getTag();
                    badge = (TextView) refs[0];
                    nameTv = (TextView) refs[1];
                    starWrap = (FrameLayout) refs[2];
                    starIcon = (UiKit.IconView) refs[3];
                } else {
                    row = new LinearLayout(MainActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setMinimumHeight(dp(72));
                    row.setPadding(dp(12), dp(12), dp(10), dp(12));

                    badge = new TextView(MainActivity.this);
                    badge.setTextSize(18.5f);
                    badge.setTypeface(UiKit.sansBold());
                    badge.setGravity(Gravity.CENTER);
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(66), dp(48));
                    blp.rightMargin = dp(14);
                    row.addView(badge, blp);

                    nameTv = new TextView(MainActivity.this);
                    nameTv.setTextSize(18.5f);
                    nameTv.setTypeface(UiKit.sansBold());
                    nameTv.setSingleLine(true);
                    nameTv.setEllipsize(TextUtils.TruncateAt.END);
                    row.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    starWrap = new FrameLayout(MainActivity.this);
                    starIcon = new UiKit.IconView(MainActivity.this, UiKit.IconView.STAR, colors.onSurfaceVariant);
                    starWrap.addView(starIcon, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
                    LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(dp(52), dp(52));
                    swLp.leftMargin = dp(6);
                    row.addView(starWrap, swLp);

                    row.setTag(new View[]{badge, nameTv, starWrap, starIcon});
                }

                // Exact Simple Mode palette: favorite cards use bright primaryContainer like "VZY" & "Home"!
                int cardBg = isFav ? colors.primaryContainer : colors.surfaceContainer;
                int cardFg = isFav ? colors.onPrimaryContainer : colors.onSurface;
                int badgeBg = isFav ? colors.surface : colors.surfaceHigh;
                int badgeFg = isFav ? colors.primary : colors.onSurface;
                row.setBackground(UiKit.ripple(MainActivity.this, cardBg, 24, colors.ripple));
                badge.setBackground(UiKit.shape(MainActivity.this, badgeBg, 16));
                badge.setTextColor(badgeFg);
                badge.setText(String.valueOf(ch.num));
                nameTv.setTextColor(cardFg);
                nameTv.setText(ch.name);
                starWrap.setBackground(UiKit.ripple(MainActivity.this,
                        isFav ? UiKit.Colors.applyAlpha(colors.onPrimaryContainer, 0x1A) : colors.surfaceHigh,
                        26, colors.ripple));
                starIcon.setIconAndTint(isFav ? UiKit.IconView.STAR_FILLED : UiKit.IconView.STAR,
                        isFav ? colors.onPrimaryContainer : colors.onSurfaceMuted);

                starWrap.setOnClickListener(v -> {
                    toggleFavorite(ch);
                    UiKit.jellyPop(starIcon, 0.72f, 0.72f, 280);
                    if (rebuildRef[0] != null) rebuildRef[0].run();
                });
                row.setOnClickListener(v -> {
                    tuneChannel(ch);
                    d.dismiss();
                });
                return row;
            }
        };
        lv.setAdapter(adapter);
        root.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        rebuildRef[0] = () -> {
            items.clear();
            String q = search.getText().toString().trim().toLowerCase(Locale.US);
            String cat = activeCat[0];
            List<TvChannel> favs = new ArrayList<>();
            List<TvChannel> rest = new ArrayList<>();
            for (TvChannel ch : fastwayChannels) {
                boolean isFav = favChannels.contains(String.valueOf(ch.num));
                if ("Favorites".equals(cat) && !isFav) continue;
                if (!"All".equals(cat) && !"Favorites".equals(cat)) {
                    if (!ch.genre.toLowerCase(Locale.US).contains(cat.toLowerCase(Locale.US))) continue;
                }
                if (!q.isEmpty()) {
                    String numStr = String.valueOf(ch.num);
                    if (!ch.name.toLowerCase(Locale.US).contains(q)
                            && !numStr.contains(q)
                            && !ch.genre.toLowerCase(Locale.US).contains(q)) {
                        continue;
                    }
                }
                if (isFav) favs.add(ch);
                else rest.add(ch);
            }
            if (!favs.isEmpty()) {
                items.add(new ChRowItem("★ FAVORITES"));
                for (TvChannel c : favs) items.add(new ChRowItem(c));
            }
            if (!rest.isEmpty()) {
                if (!favs.isEmpty()) items.add(new ChRowItem("ALL CHANNELS"));
                for (TvChannel c : rest) items.add(new ChRowItem(c));
            }
            if (items.isEmpty()) {
                items.add(new ChRowItem("No matching channels"));
            }
            adapter.notifyDataSetChanged();
        };

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { rebuildRef[0].run(); }
        });

        d.setOnDismissListener(dlg -> {
            if (activeSimpleChSearch == search) activeSimpleChSearch = null;
        });

        rebuildRef[0].run();
        d.setContentView(root);
        d.show();
        UiKit.jellyEnter(root, 0, 20f);
    }

    private void showChannelListDialog() {
        ensureChannelsLoaded();
        Dialog d = new Dialog(this, RoxTheme.fullscreenTheme(this));
        RoxTheme.applyBars(d.getWindow(), colors);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }

        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(colors.scrim);
        scrim.setPadding(dp(10), dp(42), dp(10), dp(18));

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(UiKit.shape(this, colors.surfaceLow, 28));
        sheet.setPadding(dp(16), dp(16), dp(16), dp(12));

        // Header
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Fastway Channels");
        title.setTextColor(colors.onSurface);
        title.setTextSize(20);
        title.setTypeface(UiKit.sansBold());
        TextView sub = new TextView(this);
        sub.setText(fastwayChannels.size() + " channels · ★ pinned at top");
        sub.setTextColor(colors.onSurfaceVariant);
        sub.setTextSize(12);
        titleCol.addView(title);
        titleCol.addView(sub);
        head.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView addBtn = pillButton("+ Add", colors.secondaryContainer, colors.onSecondaryContainer, 12, 7);
        addBtn.setTextSize(12.5f);
        head.addView(addBtn);

        FrameLayout closeBtn = new FrameLayout(this);
        closeBtn.setBackground(UiKit.ripple(this, colors.surfaceHigh, 18, colors.ripple));
        closeBtn.addView(new UiKit.IconView(this, UiKit.IconView.CLOSE, colors.onSurfaceVariant),
                new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER));
        closeBtn.setOnClickListener(v -> d.dismiss());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(48), dp(48));
        clp.leftMargin = dp(8);
        head.addView(closeBtn, clp);
        sheet.addView(head);

        // Search input
        EditText search = new EditText(this);
        search.setHint("Search channel name or number…");
        search.setHintTextColor(colors.onSurfaceMuted);
        search.setTextColor(colors.onSurface);
        search.setTextSize(14.5f);
        search.setSingleLine(true);
        search.setBackground(UiKit.shape(this, colors.surfaceHigh, 99));
        search.setPadding(dp(16), dp(10), dp(16), dp(10));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        sLp.topMargin = dp(12);
        sheet.addView(search, sLp);

        // Genre filter chips
        final String[] cats = {"All", "Favorites", "Punjabi", "GEC Hindi", "Movies", "Sports", "News", "Kids", "Infotainment", "Music", "Devotional"};
        final String[] activeCat = {"All"};
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        List<TextView> chipViews = new ArrayList<>();
        Runnable[] rebuildRef = new Runnable[1];

        for (String cat : cats) {
            TextView cv = new TextView(this);
            cv.setText(cat);
            cv.setTextSize(12.5f);
            cv.setTypeface(UiKit.sansMedium());
            cv.setPadding(dp(13), dp(7), dp(13), dp(7));
            cv.setOnClickListener(v -> {
                activeCat[0] = cat;
                for (int i = 0; i < cats.length; i++) {
                    boolean on = cats[i].equals(cat);
                    TextView t = chipViews.get(i);
                    t.setBackground(UiKit.ripple(this, on ? colors.primaryContainer : colors.surfaceContainer, 99, colors.ripple));
                    t.setTextColor(on ? colors.onPrimaryContainer : colors.onSurfaceVariant);
                }
                UiKit.haptic(this, hapticsEnabled, false);
                if (rebuildRef[0] != null) rebuildRef[0].run();
            });
            boolean on = "All".equals(cat);
            cv.setBackground(UiKit.ripple(this, on ? colors.primaryContainer : colors.surfaceContainer, 99, colors.ripple));
            cv.setTextColor(on ? colors.onPrimaryContainer : colors.onSurfaceVariant);
            LinearLayout.LayoutParams chlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chlp.rightMargin = dp(6);
            chipRow.addView(cv, chlp);
            chipViews.add(cv);
        }
        hsv.addView(chipRow);
        LinearLayout.LayoutParams hsvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hsvLp.topMargin = dp(10);
        hsvLp.bottomMargin = dp(8);
        sheet.addView(hsv, hsvLp);

        // High-performance recycled ListView (favorites ALWAYS pinned on top!)
        final List<ChRowItem> items = new ArrayList<>();
        ListView lv = new ListView(this);
        lv.setDivider(null);
        lv.setDividerHeight(dp(4));
        lv.setVerticalScrollBarEnabled(true);

        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return items.size(); }
            @Override public Object getItem(int pos) { return items.get(pos); }
            @Override public long getItemId(int pos) { return pos; }
            @Override public int getViewTypeCount() { return 2; }
            @Override public int getItemViewType(int pos) { return items.get(pos).header != null ? 0 : 1; }
            @Override public boolean isEnabled(int pos) { return items.get(pos).channel != null; }

            @Override
            public View getView(int pos, View convertView, ViewGroup parent) {
                ChRowItem it = items.get(pos);
                if (it.header != null) {
                    TextView tv = convertView instanceof TextView ? (TextView) convertView : new TextView(MainActivity.this);
                    tv.setText(it.header);
                    tv.setTextColor(colors.onSurfaceVariant);
                    tv.setTextSize(11);
                    tv.setLetterSpacing(0.08f);
                    tv.setTypeface(UiKit.sansBold());
                    tv.setPadding(dp(4), dp(8), dp(4), dp(4));
                    return tv;
                }
                TvChannel ch = it.channel;
                boolean isFav = favChannels.contains(String.valueOf(ch.num));

                LinearLayout row;
                TextView badge, nameTv, genreTv;
                FrameLayout starWrap;
                UiKit.IconView starIcon;
                if (convertView instanceof LinearLayout && convertView.getTag() instanceof View[]) {
                    row = (LinearLayout) convertView;
                    View[] refs = (View[]) row.getTag();
                    badge = (TextView) refs[0];
                    nameTv = (TextView) refs[1];
                    genreTv = (TextView) refs[2];
                    starWrap = (FrameLayout) refs[3];
                    starIcon = (UiKit.IconView) refs[4];
                } else {
                    row = new LinearLayout(MainActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(10), dp(9), dp(8), dp(9));

                    badge = new TextView(MainActivity.this);
                    badge.setTextSize(13.5f);
                    badge.setTypeface(UiKit.sansBold());
                    badge.setGravity(Gravity.CENTER);
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(50), dp(48));
                    blp.rightMargin = dp(12);
                    row.addView(badge, blp);

                    LinearLayout col = new LinearLayout(MainActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);
                    nameTv = new TextView(MainActivity.this);
                    nameTv.setTextColor(colors.onSurface);
                    nameTv.setTextSize(14.5f);
                    nameTv.setTypeface(UiKit.sansMedium());
                    nameTv.setSingleLine(true);
                    nameTv.setEllipsize(TextUtils.TruncateAt.END);
                    genreTv = new TextView(MainActivity.this);
                    genreTv.setTextColor(colors.onSurfaceVariant);
                    genreTv.setTextSize(11.5f);
                    genreTv.setSingleLine(true);
                    col.addView(nameTv);
                    col.addView(genreTv);
                    row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    starWrap = new FrameLayout(MainActivity.this);
                    starIcon = new UiKit.IconView(MainActivity.this, UiKit.IconView.STAR, colors.onSurfaceMuted);
                    starWrap.addView(starIcon, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
                    row.addView(starWrap, new LinearLayout.LayoutParams(dp(48), dp(48)));

                    row.setTag(new View[]{badge, nameTv, genreTv, starWrap, starIcon});
                }

                row.setBackground(UiKit.ripple(MainActivity.this, colors.surfaceContainer, 16, colors.ripple));
                badge.setBackground(UiKit.shape(MainActivity.this, isFav ? colors.primaryContainer : colors.surfaceHigh, 11));
                badge.setTextColor(isFav ? colors.onPrimaryContainer : colors.onSurface);
                badge.setText(String.valueOf(ch.num));
                nameTv.setText(ch.name);
                genreTv.setText(ch.genre);
                starIcon.setIconAndTint(isFav ? UiKit.IconView.STAR_FILLED : UiKit.IconView.STAR,
                        isFav ? colors.warningFg : colors.onSurfaceMuted);

                starWrap.setOnClickListener(v -> {
                    toggleFavorite(ch);
                    UiKit.jellyPop(starIcon, 0.7f, 0.7f, 280);
                    if (rebuildRef[0] != null) rebuildRef[0].run();
                });
                row.setOnClickListener(v -> {
                    tuneChannel(ch);
                    d.dismiss();
                });
                return row;
            }
        };
        lv.setAdapter(adapter);
        sheet.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        rebuildRef[0] = () -> {
            items.clear();
            String q = search.getText().toString().trim().toLowerCase(Locale.US);
            String cat = activeCat[0];
            List<TvChannel> favs = new ArrayList<>();
            List<TvChannel> rest = new ArrayList<>();
            for (TvChannel ch : fastwayChannels) {
                boolean isFav = favChannels.contains(String.valueOf(ch.num));
                if ("Favorites".equals(cat) && !isFav) continue;
                if (!"All".equals(cat) && !"Favorites".equals(cat)) {
                    String g = ch.genre.toLowerCase(Locale.US);
                    if (!g.contains(cat.toLowerCase(Locale.US))) continue;
                }
                if (!q.isEmpty()) {
                    String numStr = String.valueOf(ch.num);
                    if (!ch.name.toLowerCase(Locale.US).contains(q)
                            && !numStr.contains(q)
                            && !ch.genre.toLowerCase(Locale.US).contains(q)) {
                        continue;
                    }
                }
                if (isFav) favs.add(ch);
                else rest.add(ch);
            }
            if (!favs.isEmpty()) {
                items.add(new ChRowItem("FAVORITES (" + favs.size() + ")"));
                for (TvChannel c : favs) items.add(new ChRowItem(c));
            }
            if (!rest.isEmpty()) {
                if (!favs.isEmpty()) items.add(new ChRowItem("ALL CHANNELS (" + rest.size() + ")"));
                for (TvChannel c : rest) items.add(new ChRowItem(c));
            }
            if (items.isEmpty()) {
                items.add(new ChRowItem("No matching channels"));
            }
            sub.setText(fastwayChannels.size() + " channels · " + favChannels.size() + " ★ pinned at top");
            adapter.notifyDataSetChanged();
        };

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { rebuildRef[0].run(); }
        });

        addBtn.setOnClickListener(v -> showAddCustomChannelDialog(() -> rebuildRef[0].run()));

        rebuildRef[0].run();
        scrim.addView(sheet, matchParent());
        d.setContentView(scrim);
        d.show();
        UiKit.jellyEnter(sheet, 0, 28f);
    }

    private void showAddCustomChannelDialog(Runnable onAdded) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(12), dp(18), dp(4));

        EditText numEt = new EditText(this);
        numEt.setHint("Channel number (e.g. 104)");
        numEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        numEt.setSingleLine(true);

        EditText nameEt = new EditText(this);
        nameEt.setHint("Channel name");
        nameEt.setSingleLine(true);

        form.addView(numEt);
        form.addView(nameEt);

        RoxTheme.alert(MainActivity.this)
                .setTitle("Add / Update Channel")
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save & Star", (dlg, which) -> {
                    int num;
                    try {
                        num = Integer.parseInt(numEt.getText().toString().trim());
                    } catch (Exception e) {
                        toast("Enter a valid channel number");
                        return;
                    }
                    String nm = nameEt.getText().toString().trim();
                    if (num <= 0 || nm.isEmpty()) {
                        toast("Enter both number and name");
                        return;
                    }
                    try {
                        JSONArray arr = new JSONArray(prefs.getString("custom_channels", "[]"));
                        JSONArray next = new JSONArray();
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o != null && o.optInt("n") != num) next.put(o);
                        }
                        next.put(new JSONObject().put("n", num).put("name", nm).put("genre", "Custom"));
                        prefs.edit().putString("custom_channels", next.toString()).apply();
                        favChannels.add(String.valueOf(num));
                        prefs.edit().putStringSet("fav_channels", new HashSet<>(favChannels)).apply();
                        fastwayChannels = null;
                        ensureChannelsLoaded();
                        toast("Saved Ch " + num + " · " + nm);
                        if (onAdded != null) onAdded.run();
                    } catch (Exception e) {
                        toast("Couldn't save channel");
                    }
                })
                .show();
    }

    private NowPlayingCard createNowPlayingCard(boolean alwaysShowIdle, boolean showInlineMic) {
        return new NowPlayingCard(this, colors, alwaysShowIdle, showInlineMic, new NowPlayingCard.Listener() {
            @Override public void onPlayPause() {
                pressKey("playpause", true);
                nowIsPlaying = !nowIsPlaying;
                main.removeCallbacks(nowPoll);
                main.postDelayed(nowPoll, 900);
            }
            @Override public void onPrev() {
                pressKey("prev", true);
                main.removeCallbacks(nowPoll);
                main.postDelayed(nowPoll, 700);
            }
            @Override public void onNext() {
                pressKey("next", true);
                main.removeCallbacks(nowPoll);
                main.postDelayed(nowPoll, 700);
            }
            @Override public void onCardTap(boolean active, String pkg, String appLabel) {
                if (active && pkg != null && !pkg.isEmpty()) {
                    openQuickApp(pkg, appLabel.isEmpty() ? pkg : appLabel);
                } else {
                    openAiVoice(true);
                }
            }
            @Override public void onMicTap() {
                openAiVoice(true);
            }
        });
    }

    private void loadNowPlaying() {
        main.removeCallbacks(nowPoll);
        if (api.getToken().isEmpty() || (!simpleMode && !TAB_REMOTE.equals(currentTab))) return;
        safeNetExec(() -> {
            TvApi.ApiResponse r = api.nowPlaying();
            main.post(() -> {
                if (r.isUnauth()) {
                    forgetLocal();
                    return;
                }
                if (r.isOk() && r.json != null) {
                    applyVolumeState(r.json);
                    if (brightnessControl != null && r.json.has("brightnessState")) {
                        brightnessControl.seedFromSnapshotJson(r.json.optJSONObject("brightnessState"));
                    }
                    boolean active = r.json.optBoolean("active", false);
                    boolean playing = r.json.optBoolean("playing", false);
                    boolean buffering = r.json.optBoolean("buffering", false);
                    String pkg = r.json.optString("pkg", "");
                    String app = r.json.optString("app", "");
                    String title = r.json.optString("title", "");
                    String artist = r.json.optString("artist", "");
                    nowIsPlaying = active && playing;
                    nowBuffering = active && buffering;
                    lastNowTitle = active ? title : "";
                    lastNowArtist = active ? artist : "";
                    lastNowApp = active ? app : "";
                    if (fullNowCard != null) fullNowCard.updateState(active, playing, pkg, app, title, artist);
                    if (simpleNowCard != null) simpleNowCard.updateState(active, playing, pkg, app, title, artist);
                }
                if ((simpleMode || TAB_REMOTE.equals(currentTab)) && !api.getToken().isEmpty()) {
                    main.postDelayed(nowPoll, 3000);
                }
            });
        });
    }

    private void applyVolumeState(JSONObject v) {
        if (v == null || volSeek == null) return;
        int max = v.optInt("max", volMax);
        int cur = v.optInt("volume", -1);
        boolean muted = v.optBoolean("muted", false);
        if (cur >= 0) lastVol = cur;
        lastMuted = muted;
        if (max > 0 && max != volMax) {
            volMax = max;
            volSeek.setMax(max);
        }
        displayVolume(cur, muted);
    }

    private void displayVolume(int cur, boolean muted) {
        if (!volDragging && cur >= 0 && cur <= volMax) {
            volSeek.setProgress(cur);
            volValText.setText(muted ? "0" : String.valueOf(cur));
        }
        volMuteIcon.setIconAndTint(muted ? UiKit.IconView.MUTE : UiKit.IconView.SPEAKER,
                muted ? colors.error : colors.onSurface);
        volMuteBtn.setBackground(splitPillRow != null
                ? splitPillRow.volumeMuteBackground(muted ? colors.errorContainer : colors.surfaceHigh)
                : UiKit.ripple(this, muted ? colors.errorContainer : colors.surfaceHigh, 24, colors.ripple));
        if (splitPillRow != null) splitPillRow.updateVolumeSemantics(cur >= 0 ? cur : lastVol, muted);
    }

    private void scheduleVolumeSend(int v, boolean immediate) {
        pendingVol = v;
        long elapsed = SystemClock.uptimeMillis() - lastVolSendAt;
        main.removeCallbacks(volFlushRunnable);
        if (immediate || elapsed >= 45) {
            pumpVolume();
        } else {
            main.postDelayed(volFlushRunnable, 45 - elapsed);
        }
    }

    private void pumpVolume() {
        if (volPumping || pendingVol < 0) return;
        int target = pendingVol;
        pendingVol = -1;
        volPumping = true;
        lastVolSendAt = SystemClock.uptimeMillis();
        safeFastExec(() -> {
            TvApi.ApiResponse r = api.volumeSet(target);
            main.post(() -> {
                volPumping = false;
                if (r.isUnauth()) {
                    forgetLocal();
                    return;
                }
                if (r.isOk() && r.json != null && !volDragging && pendingVol < 0) {
                    applyVolumeState(r.json);
                }
                if (pendingVol >= 0) {
                    long elapsed = SystemClock.uptimeMillis() - lastVolSendAt;
                    if (elapsed >= 45 || !volDragging) pumpVolume();
                    else main.postDelayed(volFlushRunnable, 45 - elapsed);
                }
            });
        });
    }

    private void loadHealth() {
        if (api.getToken().isEmpty() || healthRamText == null) return;
        if (healthRefreshBtn != null) healthRefreshBtn.setText("…");
        safeNetExec(() -> {
            TvApi.ApiResponse r = api.health();
            diagnostics.log.event(r.isOk() ? "TV health loaded" : "TV health failed: " + r.code);
            main.post(() -> {
                if (healthRefreshBtn != null) healthRefreshBtn.setText("Refresh");
                if (r.isUnauth()) {
                    forgetLocal();
                    return;
                }
                if (!r.isOk() || r.json == null) {
                    healthRamText.setText("Offline");
                    return;
                }
                long memTotal = Math.max(1, r.json.optLong("memTotalMb", 1));
                long memUsed = r.json.optLong("memUsedMb", 0);
                int memPct = (int) Math.min(100, Math.round(memUsed * 100.0 / memTotal));
                healthRamText.setText(memUsed + " / " + memTotal + " MB (" + memPct + "%)");
                styleM3Progress(healthRamBar, memPct >= 92 ? colors.error : (memPct >= 80 ? colors.warningFg : colors.primary));
                healthRamBar.setProgress(memPct);

                long stTotal = Math.max(1, r.json.optLong("storageTotalMb", 1));
                long stAvail = r.json.optLong("storageAvailMb", 0);
                long stUsed = r.json.optLong("storageUsedMb", Math.max(0, stTotal - stAvail));
                int stPct = (int) Math.min(100, Math.round(stUsed * 100.0 / stTotal));
                healthStorageText.setText(formatMb(stAvail) + " free of " + formatMb(stTotal));
                styleM3Progress(healthStorageBar, stPct >= 90 ? colors.error : colors.onSecondaryContainer);
                healthStorageBar.setProgress(stPct);

                healthUptimeText.setText("Uptime · " + formatUptime(r.json.optLong("uptimeSec", 0)));

                runningAppsBox.removeAllViews();
                JSONArray run = r.json.optJSONArray("runningApps");
                if (run == null || run.length() == 0) {
                    TextView tv = new TextView(this);
                    tv.setText("No background streaming apps running.");
                    tv.setTextColor(colors.onSurfaceMuted);
                    tv.setTextSize(13);
                    runningAppsBox.addView(tv);
                } else {
                    TextView hdr = new TextView(this);
                    hdr.setText("RUNNING APPS");
                    hdr.setTextColor(colors.onSurfaceVariant);
                    hdr.setTextSize(11);
                    hdr.setLetterSpacing(0.08f);
                    hdr.setTypeface(UiKit.sansMedium());
                    hdr.setPadding(0, 0, 0, dp(6));
                    runningAppsBox.addView(hdr);
                    for (int i = 0; i < run.length(); i++) {
                        JSONObject o = run.optJSONObject(i);
                        if (o == null) continue;
                        String pkg = o.optString("pkg");
                        String lbl = o.optString("label", pkg);
                        LinearLayout row = new LinearLayout(this);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setPadding(0, dp(5), 0, dp(5));
                        TextView name = new TextView(this);
                        name.setText(lbl);
                        name.setTextColor(colors.onSurface);
                        name.setTextSize(14);
                        name.setTypeface(UiKit.sansMedium());
                        name.setSingleLine(true);
                        name.setEllipsize(TextUtils.TruncateAt.END);
                        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        TextView stop = pillButton("Stop", colors.errorContainer, colors.error, 14, 6);
                        stop.setTextSize(12);
                        stop.setOnClickListener(v -> applyHealthFix("kill_one", pkg, "Stopping " + lbl + "…"));
                        row.addView(stop);
                        runningAppsBox.addView(row);
                    }
                }
            });
        });
    }

    private void applyHealthFix(String action, String pkg, String msg) {
        UiKit.haptic(this, hapticsEnabled, true);
        toast(msg);
        safeNetExec(() -> {
            TvApi.ApiResponse r = api.fix(action, pkg);
            main.post(() -> {
                if (r.isUnauth()) {
                    forgetLocal();
                    return;
                }
                toast(r.isOk() ? r.json.optString("message", "Done") : r.message());
                if (!"reboot".equals(action)) {
                    main.postDelayed(this::loadHealth, 450);
                }
            });
        });
    }

    private static String formatMb(long mb) {
        if (mb >= 1024) return String.format(Locale.US, "%.1f GB", mb / 1024.0);
        return mb + " MB";
    }

    private static String formatUptime(long sec) {
        long days = sec / 86400;
        long hrs = (sec % 86400) / 3600;
        long mins = (sec % 3600) / 60;
        if (days > 0) return days + "d " + hrs + "h " + mins + "m";
        if (hrs > 0) return hrs + "h " + mins + "m";
        return Math.max(1, mins) + "m";
    }

    // ------------------------------------------------------------ remote keys (fast path)

    private void checkRemote() {
        safeNetExec(() -> {
            TvApi.ApiResponse r = api.remoteStatus();
            main.post(() -> updateRemoteState(r.isOk() ? r.json : null, r.isUnauth()));
        });
    }

    private void updateRemoteState(JSONObject r, boolean unauth) {
        if (unauth) {
            forgetLocal();
            return;
        }
        if (r == null) return;
        remoteReady = r.optBoolean("ready", false);
        remoteMsg.setVisibility(remoteReady ? View.GONE : View.VISIBLE);
        if (!remoteReady) {
            remoteMsg.setText(r.optString("message", "Connecting to TV input…"));
            main.removeCallbacks(remotePoll);
            if (!simpleMode && TAB_REMOTE.equals(currentTab)) main.postDelayed(remotePoll, 2000);
        }
    }

    private void pressKey(String k, boolean strong) {
        UiKit.haptic(this, hapticsEnabled, strong);
        enqueueKey(k, 1);
    }

    private void goHome() {
        UiKit.haptic(this, hapticsEnabled, true);
        safeFastExec(() -> {
            TvApi.ApiResponse r = api.home();
            if (r.isUnauth()) main.post(this::forgetLocal);
        });
    }

    private synchronized void queueMouseMove(int dx, int dy) {
        pendingDx += dx;
        pendingDy += dy;
        pumpMouse();
    }

    private synchronized void queueMouseWheel(int w) {
        pendingW += w;
        pumpMouse();
    }

    private synchronized void queueMouseClick(int btn) {
        pendingClicks.addLast(btn);
        pumpMouse();
    }

    private void pumpMouse() {
        synchronized (this) {
            if (mousePumping) return;
            mousePumping = true;
        }
        safeFastExec(() -> {
            while (true) {
                int dx = 0, dy = 0, w = 0, click = 0;
                synchronized (this) {
                    if (!pendingClicks.isEmpty()) {
                        click = pendingClicks.pollFirst();
                    } else if (pendingDx != 0 || pendingDy != 0 || pendingW != 0) {
                        dx = Math.max(-127, Math.min(127, pendingDx));
                        dy = Math.max(-127, Math.min(127, pendingDy));
                        w = Math.max(-127, Math.min(127, pendingW));
                        pendingDx -= dx;
                        pendingDy -= dy;
                        pendingW -= w;
                    } else {
                        mousePumping = false;
                        return;
                    }
                }
                TvApi.ApiResponse r = api.mouse(dx, dy, w, click);
                if (r.isUnauth()) {
                    synchronized (this) {
                        pendingClicks.clear();
                        pendingDx = 0; pendingDy = 0; pendingW = 0;
                        mousePumping = false;
                    }
                    main.post(this::forgetLocal);
                    return;
                }
                if (!r.isOk()) {
                    synchronized (this) {
                        pendingClicks.clear();
                        pendingDx = 0; pendingDy = 0; pendingW = 0;
                        mousePumping = false;
                    }
                    JSONObject remote = r.json != null ? r.json.optJSONObject("remote") : null;
                    main.post(() -> {
                        if (remote != null) updateRemoteState(remote, false);
                        else toast(r.message());
                    });
                    return;
                }
            }
        });
    }

    private synchronized void enqueueKey(String k, int n) {
        KeyJob last = keyQueue.peekLast();
        if (last != null && last.key.equals(k) && !"text".equals(k) && last.n + n <= 20) {
            last.n += n;
        } else {
            keyQueue.addLast(new KeyJob(k, n));
        }
        pumpQueue();
    }

    private synchronized void enqueueText(String text) {
        KeyJob last = keyQueue.peekLast();
        if (last != null && "text".equals(last.key)) {
            last.text += text;
        } else {
            keyQueue.addLast(new KeyJob(text));
        }
        pumpQueue();
    }

    private void pumpQueue() {
        synchronized (this) {
            if (pumping) return;
            pumping = true;
        }
        safeFastExec(() -> {
            while (true) {
                KeyJob job;
                synchronized (this) {
                    job = keyQueue.pollFirst();
                    if (job == null) {
                        pumping = false;
                        return;
                    }
                }
                TvApi.ApiResponse r = "text".equals(job.key) ? api.text(job.text) : api.key(job.key, job.n);
                if (r.isUnauth()) {
                    synchronized (this) { keyQueue.clear(); pumping = false; }
                    main.post(this::forgetLocal);
                    return;
                }
                if (!r.isOk()) {
                    synchronized (this) { keyQueue.clear(); pumping = false; }
                    JSONObject remote = r.json != null ? r.json.optJSONObject("remote") : null;
                    main.post(() -> {
                        if (remote != null) updateRemoteState(remote, false);
                        else toast(r.message());
                    });
                    return;
                }
                JSONObject vol = r.json != null ? r.json.optJSONObject("volume") : null;
                if (vol != null) {
                    main.post(() -> applyVolumeState(vol));
                }
            }
        });
    }

    // ------------------------------------------------------------ photos flow

    private void showPhotoSheet(String id) {
        Dialog d = new Dialog(this, RoxTheme.fullscreenTheme(this));
        RoxTheme.applyBars(d.getWindow(), colors);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(colors.scrim);
        scrim.setPadding(dp(12), dp(12), dp(12), dp(28));
        scrim.setOnClickListener(v -> d.dismiss());

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setBackground(UiKit.shape(this, colors.surfaceHigh, 24));
        group.setClipToOutline(true);

        ImageView preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
        preview.setBackgroundColor(colors.surfaceLow);
        int pw = getResources().getDisplayMetrics().widthPixels - dp(24);
        group.addView(preview, new LinearLayout.LayoutParams(pw, Math.round(pw * 9f / 16f)));
        loadPhotoThumb(id, preview, false);

        group.addView(sheetAction("Show on TV now", colors.primary, true, () -> {
            d.dismiss();
            safeNetExec(() -> {
                TvApi.ApiResponse r = api.showPhoto(id);
                main.post(() -> toast(r.isOk() ? "Showing on the TV" : r.message()));
            });
        }));
        group.addView(sheetAction("Change framing", colors.onSurface, false, () -> {
            d.dismiss();
            PhotoJob pj = new PhotoJob();
            pj.photoId = id;
            pj.replaceId = id;
            pj.keepOriginal = true;
            startPhotoQueue(pj);
        }));
        group.addView(sheetAction("Replace with another photo", colors.onSurface, false, () -> {
            d.dismiss();
            replaceTargetId = id;
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            startActivityForResult(i, REQ_REPLACE_PHOTO);
        }));
        group.addView(sheetAction("Remove from TV", colors.error, false, () -> {
            d.dismiss();
            RoxTheme.alert(MainActivity.this)
                    .setTitle("Remove this photo?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Remove", (dlg, which) -> safeNetExec(() -> {
                        TvApi.ApiResponse r = api.deletePhoto(id);
                        main.post(() -> {
                            toast(r.isOk() ? "Removed" : r.message());
                            loadState();
                        });
                    }))
                    .show();
        }));
        panel.addView(group);

        TextView cancel = sheetAction("Cancel", colors.onSurface, true, d::dismiss);
        cancel.setBackground(UiKit.ripple(this, colors.surfaceHigh, 20, colors.ripple));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(8);
        panel.addView(cancel, clp);

        scrim.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        d.setContentView(scrim);
        d.show();
        if (!UiKit.motionReduced(this)) {
            panel.setTranslationY(dp(220));
            panel.setAlpha(0f);
            panel.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(420)
                    .setInterpolator(new UiKit.JellyInterpolator(5.0f, 10.5f))
                    .start();
        }
    }

    private TextView sheetAction(String label, int color, boolean bold, Runnable action) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(color);
        tv.setTextSize(16);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(bold ? UiKit.sansBold() : UiKit.sansMedium());
        tv.setPadding(dp(16), dp(16), dp(16), dp(16));
        tv.setBackground(UiKit.ripple(this, Color.TRANSPARENT, 0, colors.ripple));
        tv.setOnClickListener(v -> action.run());
        return tv;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_VOICE_AI) {
            ArrayList<String> res = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (res != null && !res.isEmpty() && res.get(0) != null && !res.get(0).trim().isEmpty()) {
                runAiCommand(res.get(0).trim());
            }
            return;
        }
        if (requestCode == REQ_VOICE_CHANNEL) {
            ArrayList<String> res = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (res != null && !res.isEmpty() && res.get(0) != null && activeSimpleChSearch != null) {
                String spoken = res.get(0).trim();
                activeSimpleChSearch.setText(spoken);
                activeSimpleChSearch.setSelection(spoken.length());
                UiKit.haptic(this, hapticsEnabled, false);
            }
            return;
        }
        if (requestCode == REQ_VOICE_INPUT) {
            ArrayList<String> res = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (res != null && !res.isEmpty() && res.get(0) != null && !res.get(0).trim().isEmpty()) {
                String spoken = res.get(0).trim();
                safeFastExec(api::warmFast);
                enqueueText(spoken);
                suppressKbWatcher = true;
                kbPrev = kbPrev + spoken;
                kbInput.setText(kbPrev);
                kbInput.setSelection(kbPrev.length());
                suppressKbWatcher = false;
                if (imeIsSearch && !imeIsPassword) {
                    enqueueKey("enter", 1);
                    suppressKbWatcher = true;
                    kbInput.setText("");
                    kbPrev = "";
                    suppressKbWatcher = false;
                    toast("Searching: " + spoken);
                } else if (!imeIsPassword) {
                    toast("Typed: " + spoken);
                }
                UiKit.haptic(this, hapticsEnabled, true);
            }
            return;
        }
        if (requestCode == REQ_ADD_PHOTOS) {
            photoQueue.clear();
            if (data.getClipData() != null) {
                ClipData cd = data.getClipData();
                for (int i = 0; i < cd.getItemCount(); i++) {
                    PhotoJob pj = new PhotoJob();
                    pj.uri = cd.getItemAt(i).getUri();
                    photoQueue.addLast(pj);
                }
            } else if (data.getData() != null) {
                PhotoJob pj = new PhotoJob();
                pj.uri = data.getData();
                photoQueue.addLast(pj);
            }
            photoQueueTotal = photoQueue.size();
            nextPhotoJob();
        } else if (requestCode == REQ_REPLACE_PHOTO && data.getData() != null && replaceTargetId != null) {
            PhotoJob pj = new PhotoJob();
            pj.uri = data.getData();
            pj.replaceId = replaceTargetId;
            replaceTargetId = null;
            startPhotoQueue(pj);
        }
    }

    private void startPhotoQueue(PhotoJob single) {
        photoQueue.clear();
        photoQueue.addLast(single);
        photoQueueTotal = 1;
        nextPhotoJob();
    }

    private void nextPhotoJob() {
        PhotoJob job = photoQueue.pollFirst();
        if (job == null) {
            loadState();
            return;
        }
        String counter = photoQueueTotal > 1 ? (photoQueueTotal - photoQueue.size()) + " of " + photoQueueTotal : "";
        safeNetExec(() -> {
            Bitmap bmp = job.uri != null ? decodeLocalBitmap(job.uri) : decodeRemoteOriginal(job.photoId);
            main.post(() -> {
                if (bmp == null) {
                    toast("Couldn't open that photo");
                    nextPhotoJob();
                    return;
                }
                new PhotoEditorDialog(this, colors, bmp, counter, job.replaceId != null, job.keepOriginal,
                        new PhotoEditorDialog.Callback() {
                            @Override
                            public void onSend(byte[] crop, byte[] orig) {
                                uploadPhoto(job, crop, orig);
                            }
                            @Override
                            public void onCancel() {
                                bmp.recycle();
                                nextPhotoJob();
                            }
                        }).show();
            });
        });
    }

    private void uploadPhoto(PhotoJob job, byte[] crop, byte[] orig) {
        toast("Sending photo to TV…");
        safeNetExec(() -> {
            TvApi.ApiResponse r = job.replaceId != null
                    ? api.replacePhoto(job.replaceId, crop)
                    : api.addPhoto(crop);
            if (r.isOk() && !job.keepOriginal && orig != null) {
                String id = job.replaceId != null ? job.replaceId : r.json.optString("id");
                if (!id.isEmpty()) api.setOriginal(id, orig);
            }
            photoVersion = System.currentTimeMillis();
            main.post(() -> {
                toast(r.isOk() ? (job.replaceId != null ? "Updated on TV" : "Sent to TV") : r.message());
                nextPhotoJob();
            });
        });
    }

    private Bitmap decodeRemoteOriginal(String id) {
        byte[] data = api.getBytes("/api/photo?id=" + TvApi.enc(id) + "&orig=1&v=" + photoVersion, 15000);
        if (data == null) data = api.getBytes("/api/photo?id=" + TvApi.enc(id) + "&v=" + photoVersion, 15000);
        if (data == null) return null;
        return BitmapFactory.decodeByteArray(data, 0, data.length);
    }

    private Bitmap decodeLocalBitmap(Uri uri) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(is, null, bounds);
            }
            int sample = 1;
            int max = Math.max(bounds.outWidth, bounds.outHeight);
            while (max / sample > 2400) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                bmp = BitmapFactory.decodeStream(is, null, opts);
            }
            if (bmp == null) return null;
            int rot = 0;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is != null) {
                    int o = new ExifInterface(is).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                    if (o == ExifInterface.ORIENTATION_ROTATE_90) rot = 90;
                    else if (o == ExifInterface.ORIENTATION_ROTATE_180) rot = 180;
                    else if (o == ExifInterface.ORIENTATION_ROTATE_270) rot = 270;
                }
            } catch (Exception ignored) {
            }
            if (rot == 0) return bmp;
            Matrix m = new Matrix();
            m.postRotate(rot);
            Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rotated != bmp) bmp.recycle();
            return rotated;
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------ intents & YouTube

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        if ("com.rox.controller.ACTION_LAUNCH".equals(intent.getAction())) {
            String target = intent.getStringExtra("target");
            if (target != null && !api.getToken().isEmpty()) {
                if ("home".equals(target)) {
                    goHome();
                    toast("Going Home on TV");
                } else if ("cctv".equals(target)) {
                    openCctv();
                } else {
                    safeNetExec(() -> {
                        TvApi.ApiResponse r = api.openApp(target);
                        main.post(() -> toast(r.isOk() ? "Opening " + r.json.optString("opened", "app") : r.message()));
                    });
                }
            }
            return;
        }
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return;
        String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (shared == null || shared.trim().isEmpty()) return;
        if (!api.getToken().isEmpty()) {
            sendSharedToTv(shared.trim());
        } else {
            toast("Pair with your TV first to open links on TV");
        }
    }

    private void sendSharedToTv(String sharedText) {
        ShareToTvHelper.ShareTarget target = ShareToTvHelper.classify(sharedText);
        if (target.route == ShareToTvHelper.Route.REJECTED) {
            toast(target.error);
            return;
        }
        UiKit.haptic(this, hapticsEnabled, true);
        safeNetExec(() -> {
            if (target.route == ShareToTvHelper.Route.YOUTUBE) {
                TvApi.ApiResponse r = api.youtube(target.url);
                if (!r.isOk()) {
                    // Non-video YouTube link (channel/playlist/home): try general browser route
                    TvApi.ApiResponse wr = api.openUrl(target.url);
                    main.post(() -> {
                        if (destroyed || isFinishing() || isDestroyed()) return;
                        toast(wr.isOk() ? "Opening on TV" : (wr.code == 404
                                ? "Update TV Launcher to open web links" : wr.message()));
                    });
                    return;
                }
                main.post(() -> {
                    if (destroyed || isFinishing() || isDestroyed()) return;
                    toast("Playing on TV");
                });
            } else {
                TvApi.ApiResponse r = api.openUrl(target.url);
                main.post(() -> {
                    if (destroyed || isFinishing() || isDestroyed()) return;
                    if (r.isOk()) {
                        String br = r.json == null ? "" : r.json.optString("browser", "");
                        toast("net.mrowser".equals(br) ? "Opening in mrowser on TV" : "Opening on TV");
                    } else if (r.code == 404) {
                        toast("Update TV Launcher to open web links");
                    } else {
                        toast(r.message());
                    }
                });
            }
        });
    }

    // ------------------------------------------------------------ helpers

    private TextView sectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(colors.onSurfaceVariant);
        tv.setTextSize(11.5f);
        tv.setLetterSpacing(0.08f);
        tv.setTypeface(UiKit.sansMedium());
        tv.setPadding(dp(4), dp(4), 0, dp(8));
        return tv;
    }

    private TextView pillButton(String label, int bg, int fg, float hPadDp, float vPadDp) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(fg);
        tv.setTextSize(14);
        tv.setTypeface(UiKit.sansMedium());
        tv.setMinHeight(dp(48));
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(hPadDp), dp(vPadDp), dp(hPadDp), dp(vPadDp));
        tv.setBackground(UiKit.ripple(this, bg, 99, colors.ripple));
        UiKit.attachExpressivePress(tv);
        return tv;
    }

    private void copyText(String s) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("TV Remote URL", s));
            UiKit.haptic(this, hapticsEnabled, false);
            toast("Copied link");
        }
    }

    // ------------------------------------------------------------ AI Voice Assistant (2-tier Rox agent + Wake word)

    private boolean hasAudioPerm() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void syncWakeWord() {
        if (wakeEngine == null) return;
        boolean want = activityResumed && !api.getToken().isEmpty()
                && (simpleMode ? wakeEnabledSimple : wakeEnabledFull);
        boolean sheetOpen = aiDialog != null && aiDialog.isShowing();
        if (!want) {
            wakeEngine.stop();
            updateWakeBadge(false);
            return;
        }
        if (!hasAudioPerm()) {
            wakeEngine.stop();
            updateWakeBadge(false);
            if (!audioPermAsked && Build.VERSION.SDK_INT >= 23) {
                audioPermAsked = true;
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERM_AUDIO);
            }
            return;
        }
        if (sheetOpen || aiMicActive || ttsSpeaking) {
            wakeEngine.setPaused(true);
            updateWakeBadge(false);
        } else {
            if (wakeEngine.isActive()) return;
            wakeEngine.start();
            wakeEngine.setPaused(false);
            updateWakeBadge(true);
        }
    }

    private void updateWakeBadge(boolean listening) {
        if (rootAura != null && (aiDialog == null || !aiDialog.isShowing())
                && SystemClock.elapsedRealtime() >= wakeBurstUntilMs) {
            rootAura.setState(listening ? RoxAuraView.STANDBY : RoxAuraView.HIDDEN);
        }
        if (simpleWakeBadge == null) return;
        boolean permOk = hasAudioPerm();
        if (!permOk && wakeEnabledSimple) {
            simpleWakeBadge.setText("Enable Mic");
            simpleWakeBadge.setBackground(UiKit.ripple(this, colors.tertiaryContainer, 19, colors.ripple));
            simpleWakeBadge.setTextColor(colors.onTertiaryContainer);
            simpleWakeBadge.animate().cancel();
            simpleWakeBadge.setAlpha(1f);
            return;
        }
        simpleWakeBadge.setText(listening ? "● Rox" : "Rox");
        simpleWakeBadge.setBackground(UiKit.ripple(this,
                listening ? colors.primaryContainer : colors.surfaceHigh, 19, colors.ripple));
        simpleWakeBadge.setTextColor(listening ? colors.onPrimaryContainer : colors.onSurfaceVariant);
        if (listening && !UiKit.motionReduced(this)) {
            UiKit.jellyPop(simpleWakeBadge, 0.90f, 0.90f, 260);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERM_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                toast("Hands-free \"Hey Rox\" / \"Oye Rox\" ready");
                syncWakeWord();
            } else {
                updateWakeBadge(false);
            }
        } else if (requestCode == REQ_PERM_CAMERA) {
            java.util.function.Consumer<Boolean> cb = pendingQrCallback;
            pendingQrCallback = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchQrScannerDialog(cb);
            } else {
                toast("Camera permission needed to scan TV QR");
                if (cb != null) cb.accept(false);
            }
        }
    }

    private void refreshUndoCardVisibility() {
        if (undoCardView != null) {
            undoCardView.setVisibility(TvBackupStore.loadLatest(this) != null ? View.VISIBLE : View.GONE);
        }
        refreshMoreRows();
    }

    private void confirmUndoTvChanges() {
        TvBackupStore.RollbackSnapshot snap = TvBackupStore.loadLatest(this);
        if (snap == null) {
            refreshUndoCardVisibility();
            toast("No saved TV rollback snapshot yet.");
            return;
        }
        RoxTheme.alert(MainActivity.this)
                .setTitle("Undo TV Setup Changes?")
                .setMessage("Restores your previous launcher layout, animation scales, Private DNS, default browser, Quick HDMI shortcut, re-enables disabled apps, and uninstalls any optional apps added by setup.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Undo", (d, w) -> {
                    toast("Restoring TV settings…");
                    TvSetupController ctrl = new TvSetupController(this, prefs, api, makeWizardCallbacks());
                    ctrl.undoLastChanges(new TvSetupWizard.ApplySink() {
                        @Override public void onStep(int i, int t, String l, String det, int p) {}
                        @Override public void onLog(String line) {}
                        @Override public void onDone(boolean ok, String summary, String hint) {
                            refreshUndoCardVisibility();
                            toast(summary);
                            ctrl.dispose();
                        }
                    });
                })
                .show();
    }

    private TvSetupController.Callbacks makeWizardCallbacks() {
        return new TvSetupController.Callbacks() {
            @Override
            public AiAssistant.Config loadAiConfig(String providerId) {
                String pid = (providerId == null || providerId.isEmpty()) ? aiProvider : providerId;
                String k = AiAssistant.PROV_GEMINI.equals(pid)
                        ? SecureKeyStore.migrateLegacyGeminiKey(prefs)
                        : SecureKeyStore.getSecret(prefs, "ai_key_" + pid);
                String model = prefs.getString("ai_model_" + pid, "");
                return new AiAssistant.Config(pid, k, model, aiLocalUrl);
            }

            @Override
            public void saveAiConfig(String providerId, String key, String model, String localUrl) {
                if (providerId == null || providerId.isEmpty()) return;
                aiProvider = providerId;
                SharedPreferences.Editor ed = prefs.edit().putString("ai_provider", providerId);
                if (key != null && !key.trim().isEmpty()) {
                    SecureKeyStore.putSecret(ed, "ai_key_" + providerId, key.trim());
                    if (AiAssistant.PROV_GEMINI.equals(providerId)) {
                        ed.remove(SecureKeyStore.LEGACY_GEMINI_KEY);
                    }
                }
                if (model != null) {
                    ed.putString("ai_model_" + providerId, model.trim());
                }
                if (localUrl != null && !localUrl.trim().isEmpty()) {
                    aiLocalUrl = localUrl.trim();
                    ed.putString("ai_local_url", aiLocalUrl);
                }
                ed.apply();
                refreshAiSettingsUi();
            }

            @Override
            public void showOllamaMeme(Runnable onAccepted) {
                String[] memes = {
                    "Whoa there, Jeff Bezos.\n\nRunning an offline local LLM?! Did you refinance your house for 64 GB of DDR5 or sell a kidney for VRAM?\n\nMake sure your PC/Mac rig is awake on Wi-Fi.",
                    "Respect to the 1%.\n\nOnly people who survived the RAM price apocalypse with 128 GB unified memory tap \"Offline Local AI\".\n\nEnter your Ollama / LM Studio URL below.",
                    "Downloading more RAM from downloadmoreram.com…\n\nJust kidding, Chrome already ate 94% of it. Good luck hosting Llama just to personalize a TV!"
                };
                String joke = memes[ramMemeIdx++ % memes.length];
                RoxTheme.alert(MainActivity.this)
                        .setTitle("Big Money RAM Alert")
                        .setMessage(joke)
                        .setNegativeButton("I'm broke, use Cloud AI", null)
                        .setPositiveButton("My RAM can handle it", (d, w) -> {
                            if (onAccepted != null) onAccepted.run();
                        })
                        .show();
            }

            @Override
            public void onQuickHdmiUpdated(String inputName, String shortLabel) {
                quickInputName = inputName;
                quickInputLabel = sanitizeQuickLabel(shortLabel);
                prefs.edit()
                        .putString("quick_input_name", quickInputName)
                        .putString("quick_input_label", quickInputLabel)
                        .apply();
                applyQuickToggleUi();
            }

            @Override
            public void requestMicPermission() {
                if (Build.VERSION.SDK_INT >= 23 && !hasAudioPerm()) {
                    audioPermAsked = true;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERM_AUDIO);
                }
            }

            @Override
            public boolean hasMicPermission() {
                return hasAudioPerm();
            }

            @Override
            public void onFinished(String tvIp, String tok, boolean launchSimpleMode) {
                simpleMode = launchSimpleMode;
                prefs.edit()
                        .putBoolean("setup_done", true)
                        .putBoolean("simple_mode", simpleMode)
                        .apply();
                if (simpleSwitch != null && simpleSwitch.isChecked() != simpleMode) {
                    suppressSimpleSwitch = true;
                    simpleSwitch.setChecked(simpleMode);
                    suppressSimpleSwitch = false;
                }
                if (api.getToken().isEmpty()) {
                    showPairScreen();
                } else {
                    showAppShell();
                    if (!simpleMode) selectTab(currentTab);
                    loadState();
                    syncWakeWord();
                }
            }

            @Override
            public void onToast(String message) {
                toast(message);
            }

            @Override
            public void onWizardClosed() {
                refreshUndoCardVisibility();
            }

            @Override
            public void requestScanQr(java.util.function.Consumer<Boolean> onPaired) {
                startQrPairing(onPaired);
            }
        };
    }

    private void startQrPairing(java.util.function.Consumer<Boolean> onPaired) {
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingQrCallback = onPaired;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERM_CAMERA);
            return;
        }
        launchQrScannerDialog(onPaired);
    }

    private void launchQrScannerDialog(java.util.function.Consumer<Boolean> onPaired) {
        qrPairing = true;
        new QrScannerDialog(this, colors, pair -> {
            toast("Pairing with " + pair.host + "…");
            api.setHost(pair.host);
            if (pairIpInput != null) pairIpInput.setText(pair.host);
            safeNetExec(() -> {
                TvApi.ApiResponse res = api.pairWithOtp(pair.otp);
                main.post(() -> qrPairing = false);
                if (res.isOk() && res.json != null && !res.json.optString("token", "").isEmpty()) {
                    String tok = res.json.optString("token");
                    main.post(() -> {
                        api.setToken(tok);
                        rotatePairRecordId();
                        SecureKeyStore.putSecret(prefs, "token", tok);
                        prefs.edit()
                                .putString("tv_ip", pair.host)
                                .putString("host", pair.host)
                                .putBoolean("setup_done", true)
                                .apply();
                        safeFastExec(api::warmFast);
                        UiKit.haptic(this, hapticsEnabled, true);
                        toast("Paired with TV via QR");
                        if (onPaired != null) onPaired.accept(true);
                        showAppShell();
                        selectTab(currentTab);
                        loadState();
                    });
                    return;
                }
                if (QrPairParser.shouldFallbackToPrompt(res.code)) {
                    main.post(() -> {
                        toast("Older TV detected — tap Allow on TV instead");
                        if (onPaired != null) onPaired.accept(false);
                        showPairScreen();
                        startPairing();
                    });
                    return;
                }
                String msg = res.message();
                main.post(() -> {
                    toast(msg.isEmpty() ? "QR pairing failed" : msg);
                    if (onPaired != null) onPaired.accept(false);
                });
            });
        }).show(() -> qrPairing = false);
    }

    private String readBundledTvVersion() {
        try (java.io.InputStream in = getAssets().open("tv-bundle/manifest.json")) {
            byte[] buf = new byte[4096];
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            JSONObject obj = new JSONObject(new String(bo.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
            String v = obj.optString("version", "").trim();
            if (!v.isEmpty()) return v;
        } catch (Exception ignored) {
        }
        return BuildConfig.VERSION_NAME;
    }

    private String readBundledTvdVersion() {
        try (java.io.InputStream in = getAssets().open("tv-bundle/manifest.json")) {
            byte[] buf = new byte[4096];
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            JSONObject obj = new JSONObject(new String(bo.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
            String v = obj.optString("tvdVersion", "").trim();
            if (!v.isEmpty()) return v;
        } catch (Exception ignored) {
        }
        return "";
    }

    private void refreshTvUpdateCard() {
        if (tvUpdateCardView == null || tvUpdateSubView == null) return;
        boolean apkOutdated = AppUpdateChecker.isTvOutdated(connectedTvVersion, bundledTvVersion);
        boolean tvdOutdated = AppUpdateChecker.isTvdOutdated(connectedTvdVersion, bundledTvdVersion);
        boolean outdated = apkOutdated || tvdOutdated;
        tvUpdateCardView.setVisibility(outdated ? View.VISIBLE : View.GONE);
        if (outdated) {
            if (apkOutdated) {
                tvUpdateSubView.setText("TV is on v" + connectedTvVersion + " · update to v" + bundledTvVersion);
            } else {
                tvUpdateSubView.setText("TV daemon is on v" + connectedTvdVersion + " · update to v" + bundledTvdVersion);
            }
        }
        refreshMoreRows();
    }

    private void checkForAppUpdates(boolean manual) {
        if (updateChecker == null) return;
        if (!manual && updateChecker.isIgnoredForever()) return;
        safeNetExec(() -> {
            AppUpdateChecker.CheckResult res = updateChecker.checkForUpdate(BuildConfig.VERSION_NAME, manual);
            main.post(() -> {
                if (destroyed || isFinishing() || isDestroyed()) return;
                boolean tvBehind = AppUpdateChecker.isTvOrTvdOutdated(
                        connectedTvVersion, bundledTvVersion,
                        connectedTvdVersion, bundledTvdVersion);
                String tvOutdated = tvBehind
                        ? (AppUpdateChecker.isTvOutdated(connectedTvVersion, bundledTvVersion)
                                ? connectedTvVersion : connectedTvdVersion)
                        : "";
                if (res.status == AppUpdateChecker.Status.UPDATE_AVAILABLE && res.release != null) {
                    AppUpdateDialog.showUpdateAvailable(
                            this, colors, updateChecker, netPool, hapticsEnabled,
                            res.release, tvOutdated, bundledTvVersion, this::openTvQuickUpdater);
                } else if (manual) {
                    if (res.status == AppUpdateChecker.Status.ERROR) {
                        AppUpdateDialog.showStatusDialog(
                                this, colors, updateChecker,
                                "Couldn't check for updates",
                                "GitHub Releases couldn't be reached: " + res.error,
                                tvOutdated, bundledTvVersion, this::openTvQuickUpdater);
                    } else {
                        AppUpdateDialog.showStatusDialog(
                                this, colors, updateChecker,
                                "You're up to date",
                                "Rox Controller v" + BuildConfig.VERSION_NAME + " is the latest stable release.",
                                tvOutdated, bundledTvVersion, this::openTvQuickUpdater);
                    }
                }
            });
        });
    }

    private void openTvQuickUpdater() {
        if (destroyed || isFinishing() || isDestroyed()) return;
        TvQuickUpdater.show(
                this, colors, prefs, netPool,
                bundledTvVersion, bundledTvdVersion,
                this::loadState);
    }

    private void openSetupWizard() {
        TvSetupController ctrl = new TvSetupController(this, prefs, api, makeWizardCallbacks());
        TvSetupWizard.show(this, colors, ctrl);
    }

    private AiAssistant.Config currentAiConfig() {
        String k = AiAssistant.PROV_GEMINI.equals(aiProvider)
                ? SecureKeyStore.migrateLegacyGeminiKey(prefs)
                : SecureKeyStore.getSecret(prefs, "ai_key_" + aiProvider);
        String model = prefs.getString("ai_model_" + aiProvider, "");
        return new AiAssistant.Config(aiProvider, k, model, aiLocalUrl);
    }

    private void refreshAiSettingsUi() {
        AiAssistant.ProviderMeta meta = AiAssistant.metaFor(aiProvider);
        AiAssistant.Config cfg = currentAiConfig();
        if (aiProviderBtn != null) {
            aiProviderBtn.setText("Provider: " + meta.label + "  ▾");
        }
        if (aiLocalUrlInput != null) {
            aiLocalUrlInput.setVisibility(meta.isLocal ? View.VISIBLE : View.GONE);
            aiLocalUrlInput.setText(aiLocalUrl);
        }
        if (aiModelInput != null) {
            boolean showModel = !AiAssistant.PROV_NONE.equals(aiProvider);
            aiModelInput.setVisibility(showModel ? View.VISIBLE : View.GONE);
            aiModelInput.setHint("Model override (default: " + meta.defaultModelFast + ")");
            aiModelInput.setText(prefs.getString("ai_model_" + aiProvider, ""));
        }
        if (aiKeyInput != null) {
            boolean showKey = !AiAssistant.PROV_NONE.equals(aiProvider);
            ((View) aiKeyInput.getParent()).setVisibility(showKey ? View.VISIBLE : View.GONE);
            aiKeyInput.setHint(cfg.apiKey.isEmpty() ? meta.keyHint : "Key saved (leave blank to keep)");
        }
        if (aiTestKeyBtn != null) {
            boolean showTest = !AiAssistant.PROV_NONE.equals(aiProvider);
            ((View) aiTestKeyBtn.getParent()).setVisibility(showTest ? View.VISIBLE : View.GONE);
            aiTestKeyBtn.setEnabled(cfg.isReady());
            aiTestKeyBtn.setAlpha(cfg.isReady() ? 1f : 0.45f);
        }
        if (aiClearKeyBtn != null) {
            boolean hasStoredKey = !cfg.apiKey.isEmpty();
            aiClearKeyBtn.setVisibility(meta.needsKey ? View.VISIBLE : View.GONE);
            aiClearKeyBtn.setEnabled(hasStoredKey);
            aiClearKeyBtn.setAlpha(hasStoredKey ? 1f : 0.45f);
        }
        updateAiStatusLabel();
    }

    private void runAiKeyTest() {
        final AiAssistant.Config cfg = currentAiConfig();
        if (aiTestKeyBtn != null) {
            aiTestKeyBtn.setEnabled(false);
            aiTestKeyBtn.setText("Testing…");
        }
        if (aiTestStatusText != null) {
            aiTestStatusText.setText("Checking " + AiAssistant.metaFor(cfg.provider).label + "…");
            aiTestStatusText.setTextColor(colors.onSurfaceVariant);
            aiTestStatusText.setVisibility(View.VISIBLE);
        }
        safeNetExec(() -> {
            final AiAssistant.TestResult res = AiAssistant.testConnection(cfg);
            main.post(() -> {
                if (aiTestKeyBtn != null) {
                    aiTestKeyBtn.setText("Test Key");
                    aiTestKeyBtn.setEnabled(currentAiConfig().isReady());
                }
                if (aiTestStatusText != null) {
                    if (res.ok) {
                        String modelLbl = res.model.isEmpty() ? AiAssistant.metaFor(cfg.provider).shortLabel : res.model;
                        aiTestStatusText.setText("Connected ✓ · " + modelLbl + " (" + res.latencyMs + " ms)");
                        aiTestStatusText.setTextColor(colors.green);
                    } else {
                        aiTestStatusText.setText("Test failed · " + res.error);
                        aiTestStatusText.setTextColor(colors.error);
                    }
                    aiTestStatusText.setVisibility(View.VISIBLE);
                }
            });
        });
    }

    private void confirmClearAiKey() {
        final AiAssistant.ProviderMeta meta = AiAssistant.metaFor(aiProvider);
        RoxTheme.alert(MainActivity.this)
                .setTitle("Clear " + meta.label + " key?")
                .setMessage("Removes the stored API key for " + meta.label + " from this phone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear Key", (d, w) -> {
                    SharedPreferences.Editor ed = prefs.edit();
                    SecureKeyStore.removeSecret(ed, "ai_key_" + aiProvider);
                    if (AiAssistant.PROV_GEMINI.equals(aiProvider)) {
                        ed.remove(SecureKeyStore.LEGACY_GEMINI_KEY);
                    }
                    ed.apply();
                    if (aiKeyInput != null) aiKeyInput.setText("");
                    if (aiTestStatusText != null) {
                        aiTestStatusText.setVisibility(View.GONE);
                    }
                    refreshAiSettingsUi();
                    toast(meta.label + " key cleared");
                })
                .show();
    }

    private void showAiProviderDialog() {
        String[] labels = new String[AiAssistant.PROVIDERS.length];
        int checked = 0;
        for (int i = 0; i < AiAssistant.PROVIDERS.length; i++) {
            labels[i] = AiAssistant.PROVIDERS[i].label;
            if (AiAssistant.PROVIDERS[i].id.equals(aiProvider)) checked = i;
        }
        final String prevProvider = aiProvider;
        RoxTheme.alert(MainActivity.this)
                .setTitle("Choose AI Provider")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    String chosen = AiAssistant.PROVIDERS[which].id;
                    d.dismiss();
                    if (AiAssistant.PROV_OLLAMA.equals(chosen)) {
                        showRamMemeDialog(prevProvider);
                    } else {
                        aiProvider = chosen;
                        prefs.edit().putString("ai_provider", chosen).apply();
                        refreshAiSettingsUi();
                        UiKit.haptic(this, hapticsEnabled, false);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showRamMemeDialog(String fallbackProvider) {
        String[] memes = {
            "Whoa there, Jeff Bezos.\n\nRunning an offline local LLM?! Did you refinance your house for 64 GB of DDR5 or sell a kidney for VRAM?\n\nMake sure your PC/Mac rig is awake on Wi-Fi.",
            "Respect to the 1%.\n\nOnly people who survived the RAM price apocalypse with 128 GB unified memory tap \"Offline Local AI\".\n\nEnter your Ollama / LM Studio URL below.",
            "Downloading more RAM from downloadmoreram.com…\n\nJust kidding, Chrome already ate 94% of it. Good luck hosting Llama just to turn TV volume to 12!",
            "POV: You spent ₹40,000 extra on RAM so Rox can say \"Opening YouTube\" completely offline.\n\nGPU fans preparing for takeoff in 3… 2… 1…",
            "Local AI unlocked!\n\nCurrent status: flexing VRAM on the group chat while your electricity meter spins like a fidget spinner.\n\nPlug in your LAN Ollama / llama.cpp URL below."
        };
        String joke = memes[ramMemeIdx % memes.length];
        ramMemeIdx++;
        RoxTheme.alert(MainActivity.this)
                .setTitle("Big Money RAM Alert")
                .setMessage(joke)
                .setNegativeButton("I'm broke, use Cloud AI", (d, w) -> {
                    aiProvider = AiAssistant.PROV_OLLAMA.equals(fallbackProvider) ? AiAssistant.PROV_GEMINI : fallbackProvider;
                    prefs.edit().putString("ai_provider", aiProvider).apply();
                    refreshAiSettingsUi();
                })
                .setPositiveButton("My RAM can handle it", (d, w) -> {
                    aiProvider = AiAssistant.PROV_OLLAMA;
                    prefs.edit().putString("ai_provider", aiProvider).apply();
                    refreshAiSettingsUi();
                    UiKit.haptic(this, hapticsEnabled, true);
                })
                .show();
    }

    private void openExternalUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            toast("Couldn't open link: " + url);
        }
    }

    private void openAboutSheet() {
        UiKit.haptic(this, hapticsEnabled, false);
        Dialog d = new Dialog(this, RoxTheme.fullscreenTheme(this));
        RoxTheme.applyBars(d.getWindow(), colors);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(colors.scrim);
        scrim.setPadding(dp(12), dp(12), dp(12), Math.max(dp(20), lastInsetBottom + dp(10)));
        scrim.setOnClickListener(v -> d.dismiss());

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(UiKit.shape(this, colors.surfaceLow, 28));
        sheet.setPadding(dp(18), dp(18), dp(18), dp(18));
        sheet.setClickable(true);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout tBox = new LinearLayout(this);
        tBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Ashween Singh Saini");
        title.setTextColor(colors.onSurface);
        title.setTextSize(20);
        title.setTypeface(UiKit.sansBold());
        TextView sub = new TextView(this);
        sub.setText("Gabruu.Saini · Rox Designs · Punjab, India");
        sub.setTextColor(colors.primary);
        sub.setTextSize(12.5f);
        sub.setTypeface(UiKit.sansMedium());
        tBox.addView(title);
        tBox.addView(sub);
        head.addView(tBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout closeBtn = new FrameLayout(this);
        closeBtn.setBackground(UiKit.ripple(this, colors.surfaceHigh, 18, colors.ripple));
        closeBtn.addView(new UiKit.IconView(this, UiKit.IconView.CLOSE, colors.onSurfaceVariant),
                new FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER));
        closeBtn.setOnClickListener(v -> d.dismiss());
        head.addView(closeBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));
        sheet.addView(head);

        TextView bio = new TextView(this);
        bio.setText("Computer Science student, Rust systems builder & security researcher. Built Rox Controller to be fast, private, ad-free, and fork-ready for everyone.");
        bio.setTextColor(colors.onSurfaceVariant);
        bio.setTextSize(13.5f);
        bio.setLineSpacing(dp(2), 1.08f);
        bio.setPadding(0, dp(10), 0, dp(12));
        sheet.addView(bio);

        String[][] links = {
            {"Website", "gabruu-saini.online", "https://gabruu-saini.online", "0"},
            {"GitHub", "github.com/gabruu-saini", "https://github.com/gabruu-saini", "0"},
            {"Instagram", "@gabruu.saini", "https://instagram.com/gabruu.saini", "0"},
            {"Buy Me a Coffee", "buymeacoffee.com/gabruu.saini", "https://buymeacoffee.com/gabruu.saini", "1"},
            {"Source Code & Fork", "Rox-Controller on GitHub", "https://github.com/gabruu-saini/Rox-Controller", "0"},
            {"Report a Bug", "Open an issue on GitHub", "https://github.com/gabruu-saini/Rox-Controller/issues/new/choose", "0"},
        };
        for (int i = 0; i < links.length; i++) {
            final String url = links[i][2];
            boolean highlight = "1".equals(links[i][3]);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(UiKit.ripple(this, highlight ? colors.primaryContainer : colors.surfaceContainer, 18, colors.ripple));
            row.setPadding(dp(15), dp(12), dp(15), dp(12));

            LinearLayout lText = new LinearLayout(this);
            lText.setOrientation(LinearLayout.VERTICAL);
            TextView lbl = new TextView(this);
            lbl.setText(links[i][0]);
            lbl.setTextColor(highlight ? colors.onPrimaryContainer : colors.onSurface);
            lbl.setTextSize(14.5f);
            lbl.setTypeface(UiKit.sansBold());
            TextView hint = new TextView(this);
            hint.setText(links[i][1]);
            hint.setTextColor(highlight ? colors.onPrimaryContainer : colors.onSurfaceVariant);
            hint.setTextSize(12f);
            lText.addView(lbl);
            lText.addView(hint);
            row.addView(lText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView arrow = new TextView(this);
            arrow.setText("↗");
            arrow.setTextColor(highlight ? colors.onPrimaryContainer : colors.onSurfaceVariant);
            arrow.setTextSize(16f);
            arrow.setTypeface(UiKit.sansBold());
            row.addView(arrow);

            row.setOnClickListener(v -> openExternalUrl(url));
            UiKit.attachExpressivePress(row);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) rLp.topMargin = dp(7);
            sheet.addView(row, rLp);
        }

        TextView foot = new TextView(this);
        foot.setText("Rox Controller v" + BuildConfig.VERSION_NAME + " · MIT License © 2026 Ashween Singh Saini (Gabruu.Saini) / Rox Designs.");
        foot.setTextColor(colors.onSurfaceMuted);
        foot.setTextSize(11f);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(dp(4), dp(14), dp(4), 0);
        sheet.addView(foot);

        scrim.addView(sheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        d.setContentView(scrim);
        d.show();
        UiKit.jellyEnter(sheet, 0, 28f);
    }

    private void updateAiStatusLabel() {
        String statusStr;
        AiAssistant.ProviderMeta meta = AiAssistant.metaFor(aiProvider);
        AiAssistant.Config cfg = currentAiConfig();
        if (AiAssistant.PROV_NONE.equals(aiProvider)) {
            statusStr = "Built-in instant matcher only (apps, CCTV, channels, volume, sleep timer, routines). No API key or RAM flexing required.";
        } else if (meta.isLocal) {
            statusStr = "Offline Local AI active ✓ — point to your LAN Ollama / LM Studio / llama.cpp endpoint. Zero cloud fees, maximum RAM consumption.";
        } else if (cfg.isReady()) {
            statusStr = meta.label + " active ✓ — English, Hindi, Hinglish, Punjabi & TV screen control. Key stored only on this phone.";
        } else {
            statusStr = "Instant offline mode active. Add your " + meta.label + " API key below (stays privately on this phone).";
        }
        if (aiStatusText != null) aiStatusText.setText(statusStr);
        refreshMoreRows();
    }

    private void speakReply(String text, String lang) {
        if (!aiTtsEnabled || !ttsReady || tts == null || text == null || text.isEmpty()) return;
        try {
            Locale target;
            if ("pa".equals(lang)) target = new Locale("pa", "IN");
            else if ("hi".equals(lang)) target = new Locale("hi", "IN");
            else target = new Locale("en", "IN");
            int res = tts.setLanguage(target);
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale.getDefault());
            }
            ttsSpeaking = true;
            if (wakeEngine != null) wakeEngine.setPaused(true);
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ai_reply");
        } catch (Exception ignored) {
            ttsSpeaking = false;
            syncWakeWord();
        }
    }

    private void stopInlineMic() {
        aiMicActive = false;
        if (inlineSr != null) {
            try { inlineSr.stopListening(); } catch (Exception ignored) {}
            try { inlineSr.cancel(); } catch (Exception ignored) {}
            try { inlineSr.destroy(); } catch (Exception ignored) {}
            inlineSr = null;
        }
    }

    private void openAiVoice(boolean launchMicImmediately) {
        UiKit.haptic(this, hapticsEnabled, true);
        if (aiDialog != null && aiDialog.isShowing()) {
            syncWakeWord();
            if (launchMicImmediately) {
                if (api != null && !api.getToken().isEmpty()) {
                    safeNetExec(() -> api.showAiOverlay("Listening…"));
                }
                startAiMic();
            }
            return;
        }
        Dialog d = new Dialog(this, RoxTheme.fullscreenTheme(this));
        RoxTheme.applyBars(d.getWindow(), colors);
        aiDialog = d;
        syncWakeWord();
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
            }
        }
        // Full edge-to-edge scrim so RoxAuraView glows smoothly along the actual screen glass edges
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(colors.scrim);
        scrim.setOnClickListener(v -> d.dismiss());

        FrameLayout sheetWrap = new FrameLayout(this);
        sheetWrap.setPadding(dp(12), dp(12), dp(12), Math.max(dp(20), lastInsetBottom + dp(10)));
        sheetWrap.setClickable(false);
        scrim.addView(sheetWrap, matchParent());

        aiAura = new RoxAuraView(this);
        scrim.addView(aiAura, matchParent());

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(UiKit.shape(this, colors.surfaceLow, 28));
        sheet.setPadding(dp(18), dp(16), dp(18), dp(18));
        sheet.setClickable(true);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("Rox");
        title.setTextColor(colors.onSurface);
        title.setTextSize(21);
        title.setTypeface(UiKit.sansBold());
        head.addView(title);

        AiAssistant.Config aiCfgInit = currentAiConfig();
        TextView tierBadge = pillButton(aiCfgInit.isReady() ? AiAssistant.metaFor(aiCfgInit.provider).shortLabel : "Offline",
                colors.secondaryContainer, colors.onSecondaryContainer, 10, 4);
        tierBadge.setTextSize(11);
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tbLp.leftMargin = dp(8);
        head.addView(tierBadge, tbLp);

        head.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        TextView clearBtn = pillButton("Clear", colors.surfaceHigh, colors.onSurfaceVariant, 11, 5);
        clearBtn.setTextSize(11.5f);
        clearBtn.setOnClickListener(v -> {
            while (aiHistory.length() > 0) aiHistory.remove(0);
        if (learnedStore != null) learnedStore.pruneTvSpecific();
        refreshLearnedCardSub();
            if (aiDialogUser != null) aiDialogUser.setText("Say \"Hey Rox\" or tap the orb to speak");
            if (aiDialogReply != null) aiDialogReply.setText(!currentAiConfig().isReady()
                    ? "Offline mode ready." : "Memory cleared. Ready for Punjabi, Hindi, Hinglish or English.");
            if (aiStepsText != null) aiStepsText.setVisibility(View.GONE);
            if (aiOrb != null) aiOrb.setState(VoiceOrbView.IDLE);
            UiKit.haptic(this, hapticsEnabled, false);
        });
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cbLp.rightMargin = dp(8);
        head.addView(clearBtn, cbLp);

        FrameLayout closeBtn = new FrameLayout(this);
        closeBtn.setBackground(UiKit.ripple(this, colors.surfaceHigh, 18, colors.ripple));
        closeBtn.addView(new UiKit.IconView(this, UiKit.IconView.CLOSE, colors.onSurfaceVariant),
                new FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER));
        closeBtn.setOnClickListener(v -> d.dismiss());
        head.addView(closeBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));
        sheet.addView(head);

        // Clean tonal M3 voice orb (live audio-reactive RMS, thinking dots, checkmark settle)
        aiOrb = new VoiceOrbView(this, colors);
        aiOrb.setOnClickListener(v -> {
            if (aiMicActive) {
                stopInlineMic();
                aiOrb.setState(VoiceOrbView.IDLE);
                if (aiMicLabel != null) aiMicLabel.setText("Speak command");
            } else {
                startAiMic();
            }
        });
        LinearLayout.LayoutParams orbLp = new LinearLayout.LayoutParams(dp(88), dp(88));
        orbLp.gravity = Gravity.CENTER_HORIZONTAL;
        orbLp.topMargin = dp(6);
        orbLp.bottomMargin = dp(4);
        sheet.addView(aiOrb, orbLp);

        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setBackground(UiKit.shape(this, colors.surfaceContainer, 20));
        bubble.setPadding(dp(14), dp(12), dp(14), dp(12));
        aiDialogUser = new TextView(this);
        aiDialogUser.setText("Say \"Hey Rox…\" or \"Oye Rox…\" — Punjabi, Hindi, Hinglish or English");
        aiDialogUser.setTextColor(colors.onSurfaceVariant);
        aiDialogUser.setTextSize(13f);
        aiDialogReply = new TextView(this);
        aiDialogReply.setText(!currentAiConfig().isReady()
                ? "Instant commands ready (pick an AI provider in More for full smart TV control)."
                : "Ready to control the TV.");
        aiDialogReply.setTextColor(colors.onSurface);
        aiDialogReply.setTextSize(15.5f);
        aiDialogReply.setTypeface(UiKit.sansMedium());
        aiDialogReply.setPadding(0, dp(5), 0, 0);

        aiStepsText = new TextView(this);
        aiStepsText.setTextColor(colors.primary);
        aiStepsText.setTextSize(12f);
        aiStepsText.setTypeface(UiKit.sansMedium());
        aiStepsText.setPadding(0, dp(6), 0, 0);
        aiStepsText.setVisibility(View.GONE);

        bubble.addView(aiDialogUser);
        bubble.addView(aiDialogReply);
        bubble.addView(aiStepsText);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(4);
        sheet.addView(bubble, bLp);

        // One-tap example pills
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        for (String ex : buildQuickChips(cachedApps, hasFastwayInstalled(), hasCctvInput())) {
            TextView tv = pillButton(ex, colors.surfaceHigh, colors.onSurface, 13, 8);
            tv.setTextSize(12.5f);
            tv.setOnClickListener(v -> runAiCommand(ex));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(7);
            chips.addView(tv, lp);
        }
        hsv.addView(chips);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.topMargin = dp(10);
        sheet.addView(hsv, hLp);

        // Type or Speak row
        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText cmdEt = new EditText(this);
        cmdEt.setHint("Or type in English / हिंदी / ਪੰਜਾਬੀ…");
        cmdEt.setHintTextColor(colors.onSurfaceMuted);
        cmdEt.setTextColor(colors.onSurface);
        cmdEt.setTextSize(14.5f);
        cmdEt.setSingleLine(true);
        cmdEt.setImeOptions(EditorInfo.IME_ACTION_SEND);
        cmdEt.setBackground(UiKit.shape(this, colors.surfaceHigh, 99));
        cmdEt.setPadding(dp(16), dp(11), dp(16), dp(11));
        cmdEt.setOnEditorActionListener((tv, aid, ev) -> {
            String txt = cmdEt.getText().toString().trim();
            if (!txt.isEmpty()) {
                cmdEt.setText("");
                runAiCommand(txt);
            }
            return true;
        });
        inputRow.addView(cmdEt, new LinearLayout.LayoutParams(0, dp(48), 1f));

        FrameLayout sendBtn = new FrameLayout(this);
        sendBtn.setBackground(UiKit.ripple(this, colors.secondaryContainer, 23, colors.ripple));
        sendBtn.addView(new UiKit.IconView(this, UiKit.IconView.SEND, colors.onSecondaryContainer),
                new FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER));
        sendBtn.setOnClickListener(v -> {
            String txt = cmdEt.getText().toString().trim();
            if (!txt.isEmpty()) {
                cmdEt.setText("");
                runAiCommand(txt);
            }
        });
        UiKit.attachExpressivePress(sendBtn);
        LinearLayout.LayoutParams sndLp = new LinearLayout.LayoutParams(dp(48), dp(48));
        sndLp.leftMargin = dp(8);
        inputRow.addView(sendBtn, sndLp);

        LinearLayout.LayoutParams irLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        irLp.topMargin = dp(10);
        sheet.addView(inputRow, irLp);

        // Big Speak button
        LinearLayout micBtn = new LinearLayout(this);
        micBtn.setOrientation(LinearLayout.HORIZONTAL);
        micBtn.setGravity(Gravity.CENTER);
        micBtn.setBackground(UiKit.ripple(this, colors.primary, 99, colors.ripple));
        micBtn.addView(new UiKit.IconView(this, UiKit.IconView.MIC, colors.onPrimary),
                new LinearLayout.LayoutParams(dp(20), dp(20)));
        aiMicLabel = new TextView(this);
        aiMicLabel.setText("Speak command");
        aiMicLabel.setTextColor(colors.onPrimary);
        aiMicLabel.setTextSize(16f);
        aiMicLabel.setTypeface(UiKit.sansBold());
        aiMicLabel.setPadding(dp(8), 0, 0, 0);
        micBtn.addView(aiMicLabel);
        micBtn.setOnClickListener(v -> startAiMic());
        UiKit.attachExpressivePress(micBtn);
        LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        mbLp.topMargin = dp(10);
        sheet.addView(micBtn, mbLp);

        sheetWrap.addView(sheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        d.setContentView(scrim);
        d.setOnDismissListener(dlg -> {
            stopInlineMic();
            if (aiAura != null) {
                aiAura.setState(RoxAuraView.HIDDEN);
                aiAura = null;
            }
            aiDialog = null;
            aiDialogUser = null;
            aiDialogReply = null;
            aiStepsText = null;
            aiMicLabel = null;
            aiOrb = null;
            syncWakeWord();
        });
        d.show();
        UiKit.jellyEnter(sheet, 0, 32f);
        boolean fromWake = wokeFromEngine;
        if (aiAura != null) {
            aiAura.setState(fromWake ? RoxAuraView.WAKE_BURST
                    : (launchMicImmediately ? RoxAuraView.LISTENING : RoxAuraView.THINKING));
        }

        if (launchMicImmediately) {
            // After a hands-free "Hey Rox" wake, wait ~280ms so on-device SODA finishes releasing AudioRecord.
            wokeFromEngine = false;
            if (fromWake) {
                if (aiDialogUser != null) aiDialogUser.setText("I'm listening…");
                if (aiOrb != null) aiOrb.setState(VoiceOrbView.LISTENING);
                if (aiMicLabel != null) aiMicLabel.setText("Listening…");
                main.postDelayed(() -> {
                    if (aiDialog == d && d.isShowing()) startAiMic();
                }, 320L);
            } else {
                startAiMic();
            }
        } else {
            wokeFromEngine = false;
        }
    }

    private void refreshLearnedCardSub() {
        if (learnedSubView == null) return;
        int n = learnedStore == null ? 0 : learnedStore.entryCount();
        learnedSubView.setText(n == 0
                ? "Auto-learns after 3 verified uses · offline"
                : n + " saved · instant offline replay (no cloud)");
    }

    private Set<String> cachedAppPkgSet() {
        Set<String> out = new HashSet<>();
        if (cachedApps != null) {
            for (int i = 0; i < cachedApps.length(); i++) {
                JSONObject o = cachedApps.optJSONObject(i);
                if (o == null) continue;
                String pkg = o.optString("pkg", "").trim();
                if (!pkg.isEmpty()) out.add(pkg);
            }
        }
        return out;
    }

    private Set<String> cachedInputNameSet() {
        Set<String> out = new HashSet<>();
        if (cachedInputs != null) {
            for (int i = 0; i < cachedInputs.length(); i++) {
                JSONObject o = cachedInputs.optJSONObject(i);
                if (o == null) continue;
                String label = o.optString("label", "").trim();
                if (!label.isEmpty()) out.add(label);
            }
        }
        return out;
    }

    private void startAiMic() {
        startAiMic(true);
    }

    private void startAiMic(boolean preferOffline) {
        UiKit.haptic(this, hapticsEnabled, true);
        if (tts != null) try { tts.stop(); ttsSpeaking = false; } catch (Exception ignored) {}
        if (wakeEngine != null) wakeEngine.setPaused(true);

        if (hasAudioPerm() && SpeechRecognizer.isRecognitionAvailable(this)) {
            stopInlineMic();
            aiMicActive = true;
            if (aiOrb != null) aiOrb.setState(VoiceOrbView.LISTENING);
            if (aiAura != null) aiAura.setState(RoxAuraView.LISTENING);
            if (aiMicLabel != null) aiMicLabel.setText("Listening…");
            if (aiDialogUser != null) aiDialogUser.setText(preferOffline ? "Listening (offline)…" : "Listening…");
            try {
                inlineSr = SpeechRecognizer.createSpeechRecognizer(this);
                inlineSr.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle params) {}
                    @Override public void onBeginningOfSpeech() {}
                    @Override public void onRmsChanged(float rmsdB) {
                        if (aiOrb != null) aiOrb.setRms(rmsdB);
                        if (aiAura != null) aiAura.setRms(rmsdB);
                    }
                    @Override public void onBufferReceived(byte[] buffer) {}
                    @Override public void onEndOfSpeech() {
                        if (aiOrb != null) aiOrb.setState(VoiceOrbView.THINKING);
                        if (aiAura != null) aiAura.setState(RoxAuraView.THINKING);
                    }
                    @Override public void onError(int error) {
                        stopInlineMic();
                        if (preferOffline && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                                || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)) {
                            // Graceful fallback if offline speech pack is not downloaded yet
                            startAiMic(false);
                            return;
                        }
                        if (aiMicLabel != null) aiMicLabel.setText("Speak command");
                        if (aiOrb != null) aiOrb.setState(VoiceOrbView.IDLE);
                        if (aiAura != null) aiAura.setState(RoxAuraView.HIDDEN);
                        if (aiDialogUser != null) {
                            if (error == SpeechRecognizer.ERROR_NO_MATCH
                                    || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                                aiDialogUser.setText("Didn't catch that — tap orb or Speak to try again.");
                            } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                                aiDialogUser.setText("Mic permission needed — tap Enable Mic or allow in Settings.");
                            } else if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                                    || error == SpeechRecognizer.ERROR_AUDIO) {
                                aiDialogUser.setText("Mic was busy — tap Speak to try again.");
                            } else {
                                aiDialogUser.setText("Voice error (" + error + ") — tap Speak to retry.");
                            }
                        }
                    }
                    @Override public void onPartialResults(Bundle partial) {
                        ArrayList<String> list = partial == null ? null : partial.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (list != null && !list.isEmpty() && aiDialogUser != null) {
                            aiDialogUser.setText("\"" + list.get(0) + "\"");
                        }
                    }
                    @Override public void onResults(Bundle results) {
                        stopInlineMic();
                        if (aiMicLabel != null) aiMicLabel.setText("Speak command");
                        ArrayList<String> list = results == null ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (list != null && !list.isEmpty() && list.get(0) != null && !list.get(0).trim().isEmpty()) {
                            runAiCommandCandidates(list);
                        } else if (aiOrb != null) {
                            aiOrb.setState(VoiceOrbView.IDLE);
                        }
                    }
                    @Override public void onEvent(int type, Bundle params) {}
                });
                Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                String voiceLocale = AiAssistant.speechLocaleForVoiceLang(prefs.getString("voice_lang", "en"));
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, voiceLocale);
                intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
                intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, LearnedPlaybookStore.MAX_BEST_RESULTS);
                if (preferOffline) {
                    intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
                }
                inlineSr.startListening(intent);
                return;
            } catch (Exception e) {
                stopInlineMic();
            }
        }
        try {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, AiAssistant.speechLocaleForVoiceLang(prefs.getString("voice_lang", "en")));
            i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, LearnedPlaybookStore.MAX_BEST_RESULTS);
            if (preferOffline) {
                i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            }
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak a TV command (English / हिंदी / ਪੰਜਾਬੀ)");
            startActivityForResult(i, REQ_VOICE_AI);
        } catch (Exception e) {
            toast("Voice input not available on this phone");
        }
    }

    private void setAiStepStatus(String status) {
        main.post(() -> {
            if (aiStepsText == null) return;
            if (status == null || status.isEmpty()) {
                aiStepsText.setVisibility(View.GONE);
            } else {
                aiStepsText.setText(status);
                aiStepsText.setVisibility(View.VISIBLE);
            }
        });
    }

    private void appendAiHistory(String userText, String replyText, String actionTrace) {
        AiAssistant.appendHistoryEntry(aiHistory, userText, replyText, actionTrace);
    }

    private AiAssistant.TvContext buildTvContext(String stateSummary, boolean hasFastway, boolean fwOpen,
                                                 boolean spOpen, String fgPkg, String userText) {
        List<AiAssistant.AppRef> apps = new ArrayList<>();
        if (cachedApps != null) {
            for (int i = 0; i < cachedApps.length() && apps.size() < 30; i++) {
                JSONObject o = cachedApps.optJSONObject(i);
                if (o == null) continue;
                String pkg = o.optString("pkg", "").trim();
                String label = o.optString("label", "").trim();
                if (!pkg.isEmpty() || !label.isEmpty()) {
                    apps.add(new AiAssistant.AppRef(label, pkg));
                }
            }
        }
        List<String> inputs = new ArrayList<>();
        if (cachedInputs != null) {
            for (int i = 0; i < cachedInputs.length() && inputs.size() < 12; i++) {
                JSONObject o = cachedInputs.optJSONObject(i);
                if (o == null) continue;
                String label = o.optString("label", "").trim();
                if (!label.isEmpty()) inputs.add(label);
            }
        }
        String hint = AppPlaybookStore.hintFor(this, fgPkg, userText);
        return new AiAssistant.TvContext(apps, inputs, hasFastway, fwOpen, spOpen,
                stateSummary, tvScreenWidth, tvScreenHeight, hint);
    }

    private boolean hasCctvInput() {
        if (cachedInputs == null) return false;
        for (int i = 0; i < cachedInputs.length(); i++) {
            JSONObject o = cachedInputs.optJSONObject(i);
            if (o == null) continue;
            String lbl = o.optString("label", "").toLowerCase(Locale.US);
            if (lbl.contains("cctv") || lbl.contains("nvr") || lbl.contains("camera")) return true;
        }
        return false;
    }

    static List<String> buildQuickChips(JSONArray apps, boolean hasFastway, boolean hasCctv) {
        List<String> chips = new ArrayList<>();
        boolean hasYt = false, hasSpotify = false, hasPrime = false, hasPlex = false, hasBrowser = false, hasKodi = false;
        if (apps != null) {
            for (int i = 0; i < apps.length(); i++) {
                JSONObject o = apps.optJSONObject(i);
                if (o == null) continue;
                String pkg = o.optString("pkg", "").toLowerCase(Locale.US);
                String lbl = o.optString("label", "").toLowerCase(Locale.US);
                if ("com.google.android.youtube.tv".equals(pkg) || lbl.equals("youtube")) hasYt = true;
                if ("com.spotify.tv.android".equals(pkg) || lbl.contains("spotify")) hasSpotify = true;
                if ("com.amazon.amazonvideo.livingroom".equals(pkg) || lbl.contains("prime")) hasPrime = true;
                if ("com.plexapp.android".equals(pkg) || lbl.equals("plex")) hasPlex = true;
                if ("net.mrowser".equals(pkg) || lbl.contains("mrowser") || lbl.contains("browser")) hasBrowser = true;
                if ("org.xbmc.kodi".equals(pkg) || lbl.equals("kodi")) hasKodi = true;
            }
        }
        if (hasYt) chips.add("Open YouTube");
        if (hasSpotify) chips.add("Open Spotify");
        if (hasPrime) chips.add("Open Prime Video");
        if (hasPlex) chips.add("Open Plex");
        if (hasBrowser) chips.add("Open browser");
        if (hasKodi) chips.add("Open file explorer");
        if (hasFastway && chips.size() < 6) chips.add("Next channel");
        if (hasCctv && chips.size() < 6) chips.add("CCTV");
        String[] fallbacks = {"Check TV RAM", "Turn volume up", "Movie mode", "Sleep in 30 min"};
        for (String fb : fallbacks) {
            if (chips.size() >= 7) break;
            if (!chips.contains(fb)) chips.add(fb);
        }
        return chips.size() > 7 ? chips.subList(0, 7) : chips;
    }

    private boolean hasFastwayInstalled() {
        if (cachedApps == null) return false;
        for (int i = 0; i < cachedApps.length(); i++) {
            JSONObject o = cachedApps.optJSONObject(i);
            if (o == null) continue;
            String pkg = o.optString("pkg", "").toLowerCase(Locale.US);
            String label = o.optString("label", "").toLowerCase(Locale.US);
            if (pkg.contains("fastway") || label.contains("fastway")) return true;
        }
        return false;
    }

    private String formatLiveStateSummary(boolean fwSnapshot, boolean spSnapshot, String fgSnapshot) {
        String playback = nowIsPlaying ? "playing"
                : (nowBuffering ? "buffering" : (!lastNowTitle.isEmpty() ? "paused" : "idle"));
        StringBuilder sb = new StringBuilder();
        sb.append("vol=").append(lastVol >= 0 ? lastVol : "?").append('/').append(volMax)
          .append(", muted=").append(lastMuted)
          .append(", playback=").append(playback)
          .append(", fastway=").append(fwSnapshot)
          .append(", spotify=").append(spSnapshot);
        if (!fgSnapshot.isEmpty()) sb.append(", fg=").append(fgSnapshot);
        if (!lastNowApp.isEmpty()) sb.append(", media_app=").append(lastNowApp);
        if (!lastNowTitle.isEmpty()) sb.append(", title=").append(lastNowTitle);
        if (!lastNowArtist.isEmpty()) sb.append(", artist=").append(lastNowArtist);
        long sleepRemMs = sleepTimerEndMs - System.currentTimeMillis();
        if (sleepRemMs > 0L) {
            long remMin = Math.max(1L, Math.round(sleepRemMs / 60_000.0));
            sb.append(", sleep_timer_min=").append(remMin);
        }
        return sb.toString();
    }

    private void refreshLiveStateForAi() {
        if (api == null || api.getToken().isEmpty()) return;
        try {
            TvApi.ApiResponse nr = api.nowPlaying();
            if (nr.isOk() && nr.json != null) {
                int max = nr.json.optInt("max", volMax);
                int cur = nr.json.optInt("volume", -1);
                if (max > 0) volMax = max;
                if (cur >= 0) lastVol = cur;
                lastMuted = nr.json.optBoolean("muted", lastMuted);
                boolean active = nr.json.optBoolean("active", false);
                nowIsPlaying = active && nr.json.optBoolean("playing", false);
                nowBuffering = active && nr.json.optBoolean("buffering", false);
                lastNowTitle = active ? nr.json.optString("title", "") : "";
                lastNowArtist = active ? nr.json.optString("artist", "") : "";
                lastNowApp = active ? nr.json.optString("app", "") : "";
                String npkg = nr.json.optString("pkg", "");
                if (!npkg.isEmpty()) currentFgPkg = npkg;
            }
        } catch (Exception ignored) {
        }
    }

    private JSONArray snapshotAiHistory() {
        JSONArray copy = new JSONArray();
        try {
            for (int i = 0; i < aiHistory.length(); i++) copy.put(aiHistory.getJSONObject(i));
        } catch (Exception ignored) {}
        return copy;
    }

    private void runAiCommand(String text) {
        runAiCommandCandidates(Collections.singletonList(text));
    }

    private void runAiCommandCandidates(List<String> candidates) {
        if (candidates == null || candidates.isEmpty()) return;
        final String primaryText = candidates.get(0) == null ? "" : candidates.get(0).trim();
        if (primaryText.isEmpty()) return;
        stopInlineMic();
        if (aiMicLabel != null) aiMicLabel.setText("Speak command");
        if (aiDialog == null || !aiDialog.isShowing()) {
            openAiVoice(false);
        }
        if (aiDialogUser != null) aiDialogUser.setText("You: \"" + primaryText + "\"");
        if (aiDialogReply != null) aiDialogReply.setText("Thinking…");
        if (aiOrb != null) aiOrb.setState(VoiceOrbView.THINKING);
        if (aiAura != null) {
            long remBurst = wakeBurstUntilMs - SystemClock.elapsedRealtime();
            if (remBurst > 0L) {
                aiAura.setState(RoxAuraView.WAKE_BURST);
                final RoxAuraView auraRef = aiAura;
                main.postDelayed(() -> {
                    if (aiAura == auraRef && auraRef.getState() == RoxAuraView.WAKE_BURST) {
                        auraRef.setState(RoxAuraView.THINKING);
                    }
                }, remBurst);
            } else {
                aiAura.setState(RoxAuraView.THINKING);
            }
        }
        setAiStepStatus("");

        ensureChannelsLoaded();
        final boolean hasFwInstalled = hasFastwayInstalled() || fastwayActive;
        List<AiAssistant.ChannelRef> refs = new ArrayList<>();
        if (hasFwInstalled && fastwayChannels != null) {
            for (TvChannel c : fastwayChannels) refs.add(new AiAssistant.ChannelRef(c.num, c.name, c.genre));
        }
        final AiAssistant.Config aiCfg = currentAiConfig();
        final JSONArray histSnapshot = snapshotAiHistory();
        final Set<String> appPkgs = cachedAppPkgSet();
        final Set<String> inputNames = cachedInputNameSet();

        safeNetExec(() -> {
            final boolean overlayReady = api != null && !api.getToken().isEmpty();
            if (overlayReady) api.showAiOverlay("Thinking…");
            try {
                String screenObs = null;
                String actionFeedback = null;
                boolean uiUnreadable = false;
                AiAssistant.Plan lastPlan = null;
                boolean lastHadFailure = false;
                boolean completedOnLoop0 = false;
                String effectiveText = primaryText;
                String finalReply = "Done!";
                String finalLang = AiAssistant.detectLangCode(primaryText);
                StringBuilder stepsLog = new StringBuilder();
                StringBuilder fullTrace = new StringBuilder();

                // N-best offline evaluation: hardcoded tryLocal() ALWAYS wins over LearnedPlaybookStore
                boolean fwInit = fastwayActive;
                String fgInit = currentFgPkg == null ? "" : currentFgPkg;
                boolean spInit = fgInit.toLowerCase(Locale.US).contains("spotify");
                LearnedPlaybookStore.NBestDecision nbest = learnedStore == null
                        ? new LearnedPlaybookStore.NBestDecision(
                                LearnedPlaybookStore.NBestSource.AI_FALLBACK, primaryText, null, null)
                        : learnedStore.resolveNBest(candidates, appPkgs,
                                cand -> AiAssistant.tryLocal(cand, refs, fwInit, spInit));
                effectiveText = nbest.utterance.isEmpty() ? primaryText : nbest.utterance;
                boolean skipLlm = false;

                if (nbest.source == LearnedPlaybookStore.NBestSource.TIER0_LOCAL && nbest.plan != null) {
                    lastPlan = nbest.plan;
                    finalLang = nbest.plan.lang;
                    ExecOutcome out = executeAiActions(nbest.plan, stepsLog, aiCfg.isReady() ? "1" : "", false);
                    finalReply = out.reply;
                    fullTrace.append(out.actionTrace);
                    lastHadFailure = out.hadFailure;
                    skipLlm = true;
                } else if (nbest.source == LearnedPlaybookStore.NBestSource.LEARNED
                        && nbest.plan != null && nbest.learnedEntry != null) {
                    appendStep(stepsLog, "⚡ Instant · Learned");
                    setAiStepStatus("⚡ Instant · Learned");
                    if (overlayReady) api.showAiOverlay("⚡ Instant · Learned");
                    ExecOutcome out = executeAiActions(nbest.plan, stepsLog, aiCfg.isReady() ? "1" : "", false);
                    if (!out.hadFailure && !out.actionTrace.contains("-> err")) {
                        lastPlan = nbest.plan;
                        finalLang = nbest.plan.lang;
                        finalReply = out.reply;
                        fullTrace.append(out.actionTrace);
                        skipLlm = true;
                    } else {
                        // Self-heal: remove broken learned shortcut and fall through once to LLM
                        learnedStore.recordFailure(nbest.learnedEntry.key);
                        main.post(this::refreshLearnedCardSub);
                        appendStep(stepsLog, "Shortcut expired · Asking AI…");
                        setAiStepStatus(stepsLog.toString());
                    }
                }

                if (!skipLlm) {
                    for (int loop = 0; loop < 3; loop++) {
                        if (loop > 0) refreshLiveStateForAi();
                        boolean fwSnapshot = fastwayActive;
                        String fgSnapshot = currentFgPkg == null ? "" : currentFgPkg;
                        boolean spSnapshot = fgSnapshot.toLowerCase(Locale.US).contains("spotify");
                        String stateSummary = formatLiveStateSummary(fwSnapshot, spSnapshot, fgSnapshot);
                        AiAssistant.TvContext tvCtx = buildTvContext(stateSummary, hasFwInstalled, fwSnapshot, spSnapshot, fgSnapshot, effectiveText);

                        AiAssistant.Plan plan = AiAssistant.plan(effectiveText, aiCfg, refs, tvCtx, histSnapshot, screenObs, actionFeedback);
                        lastPlan = plan;
                        finalLang = plan.lang;
                        if (plan.fromAi) {
                            appendStep(stepsLog, plan.modelBadge.isEmpty() ? (plan.usedTier2 ? "Smart AI" : "Fast AI") : plan.modelBadge);
                            setAiStepStatus(stepsLog.toString());
                            if (overlayReady) api.showAiOverlay(plan.modelBadge.isEmpty() ? "Running…" : plan.modelBadge);
                        }
                        ExecOutcome out = executeAiActions(plan, stepsLog, aiCfg.isReady() ? "1" : "", uiUnreadable);
                        lastHadFailure = out.hadFailure;
                        if (out.screenUnreadable) uiUnreadable = true;
                        if (!out.actionTrace.isEmpty()) {
                            if (fullTrace.length() > 0) fullTrace.append(", ");
                            fullTrace.append(out.actionTrace);
                        }
                        finalReply = out.reply;
                        if (loop < 2 && aiCfg.isReady()) {
                            if (out.nextScreenObs != null) {
                                screenObs = out.nextScreenObs;
                                actionFeedback = out.actionTrace.isEmpty() ? null : out.actionTrace;
                                String label = out.screenUnreadable ? "Using playbook…" : "Reading TV screen…";
                                appendStep(stepsLog, label);
                                setAiStepStatus(stepsLog.toString());
                                if (overlayReady) api.showAiOverlay(label);
                                continue;
                            }
                            if (out.hadFailure && !out.actionTrace.isEmpty()) {
                                screenObs = null;
                                actionFeedback = out.actionTrace;
                                appendStep(stepsLog, "Retrying…");
                                setAiStepStatus(stepsLog.toString());
                                if (overlayReady) api.showAiOverlay("Retrying…");
                                continue;
                            }
                        }
                        completedOnLoop0 = (loop == 0);
                        break;
                    }

                    // Candidate recording / 3-hit promotion (single-turn verified AI success only)
                    if (learnedStore != null && completedOnLoop0 && lastPlan != null
                            && lastPlan.fromAi && lastPlan.error == null
                            && !lastHadFailure && !fullTrace.toString().contains("-> err")) {
                        boolean openAppOk = true;
                        if (lastPlan.actions != null && lastPlan.actions.length() == 1) {
                            JSONObject a0 = lastPlan.actions.optJSONObject(0);
                            if (a0 != null && "open_app".equals(a0.optString("type", ""))) {
                                String targetPkg = a0.optString("app", "").trim();
                                try { Thread.sleep(400); } catch (InterruptedException ignored) {}
                                refreshLiveStateForAi();
                                openAppOk = (!targetPkg.isEmpty()
                                        && (targetPkg.equalsIgnoreCase(currentFgPkg) || isAppRunningOnTv(targetPkg)));
                            }
                        }
                        boolean promoted = learnedStore.observeVerifiedSuccess(
                                effectiveText, 0, lastPlan, false, fullTrace.toString(),
                                finalReply, appPkgs, inputNames, hasFwInstalled, openAppOk);
                        if (promoted) {
                            main.post(this::refreshLearnedCardSub);
                        }
                    }
                }

                if (lastPlan != null && lastPlan.error == null) {
                    appendAiHistory(effectiveText, finalReply, fullTrace.toString());
                }
                final String replyToShow = finalReply;
                final String langToSpeak = finalLang;
                main.post(() -> {
                    if (destroyed || isFinishing() || isDestroyed()) return;
                    if (aiOrb != null) aiOrb.setState(VoiceOrbView.DONE);
                    long remBurst = wakeBurstUntilMs - SystemClock.elapsedRealtime();
                    if (aiAura != null) {
                        if (remBurst > 0L) {
                            final RoxAuraView auraRef = aiAura;
                            main.postDelayed(() -> {
                                if (aiAura == auraRef) auraRef.setState(RoxAuraView.DONE);
                            }, remBurst);
                        } else {
                            aiAura.setState(RoxAuraView.DONE);
                        }
                    }
                    if (aiDialogReply != null) {
                        aiDialogReply.setText(replyToShow);
                        UiKit.jellyPop(aiDialogReply, 0.96f, 0.96f, 240);
                    } else {
                        toast(replyToShow);
                    }
                    speakReply(replyToShow, langToSpeak);
                    UiKit.haptic(this, hapticsEnabled, true);
                });
            } finally {
                if (overlayReady) api.clearOverlay();
            }
        });
    }

    private static void appendStep(StringBuilder sb, String step) {
        if (sb.length() > 0) sb.append(" · ");
        sb.append(step);
    }

    private static final class ExecOutcome {
        final String reply;
        final String nextScreenObs;
        final String actionTrace;
        final boolean hadFailure;
        final boolean screenUnreadable;

        ExecOutcome(String reply, String nextScreenObs) {
            this(reply, nextScreenObs, "", false, false);
        }

        ExecOutcome(String reply, String nextScreenObs, String actionTrace, boolean hadFailure) {
            this(reply, nextScreenObs, actionTrace, hadFailure, false);
        }

        ExecOutcome(String reply, String nextScreenObs, String actionTrace, boolean hadFailure, boolean screenUnreadable) {
            this.reply = reply;
            this.nextScreenObs = nextScreenObs;
            this.actionTrace = actionTrace == null ? "" : actionTrace;
            this.hadFailure = hadFailure;
            this.screenUnreadable = screenUnreadable;
        }
    }

    private static void appendActionTrace(StringBuilder trace, String actionTag, boolean ok, String detail) {
        if (trace == null) return;
        if (trace.length() > 0) trace.append(", ");
        trace.append('[').append(actionTag).append(" -> ").append(ok ? "ok" : "err");
        if (!ok && detail != null && !detail.trim().isEmpty()) {
            String clean = detail.replace('\n', ' ').trim();
            if (clean.length() > 48) clean = clean.substring(0, 48).trim();
            trace.append(':').append(clean);
        }
        trace.append(']');
    }

    static boolean isScreenUnreadable(JSONObject json) {
        if (json == null) return true;
        if (json.optBoolean("secure", false)) return true;
        JSONArray nodes = json.optJSONArray("nodes");
        return nodes == null || nodes.length() <= 1;
    }

    static String unreadableScreenObs(JSONObject json, String reason) {
        try {
            JSONObject out = new JSONObject()
                    .put("unreadable_screen", true)
                    .put("reason", (reason == null || reason.isEmpty()) ? "unreadable" : reason)
                    .put("nodes", new JSONArray());
            if (json != null) {
                String pkg = json.optString("pkg", "");
                if (!pkg.isEmpty()) out.put("pkg", pkg);
                if (json.optBoolean("secure", false)) out.put("secure", true);
                int w = json.optInt("width", 0);
                int h = json.optInt("height", 0);
                if (w > 0 && h > 0) out.put("width", w).put("height", h);
            }
            return out.toString();
        } catch (Exception e) {
            return "{\"unreadable_screen\":true,\"nodes\":[]}";
        }
    }

    static String compactUiObs(JSONObject json) {
        if (json == null) return "{\"secure\":true,\"unreadable_screen\":true,\"nodes\":[]}";
        int w = json.optInt("width", 0);
        int h = json.optInt("height", 0);
        if (json.optBoolean("secure", false)) {
            return unreadableScreenObs(json, "secure_screen");
        }
        JSONArray src = json.optJSONArray("nodes");
        if (src == null || src.length() <= 1) {
            return unreadableScreenObs(json, "sparse_nodes");
        }
        JSONArray slim = new JSONArray();
        if (src != null) {
            for (int i = 0; i < Math.min(45, src.length()); i++) {
                JSONObject n = src.optJSONObject(i);
                if (n == null) continue;
                try {
                    JSONObject item = new JSONObject();
                    String t = n.optString("t", "");
                    String d = n.optString("d", "");
                    String id = n.optString("id", "");
                    if (!t.isEmpty()) item.put("t", t);
                    if (!d.isEmpty()) item.put("d", d);
                    if (!id.isEmpty()) item.put("id", id);
                    item.put("x", n.optInt("x", 0)).put("y", n.optInt("y", 0));
                    if (n.optBoolean("c", false)) item.put("c", true);
                    if (n.optBoolean("f", false)) item.put("f", true);
                    slim.put(item);
                } catch (Exception ignored) {
                }
            }
        }
        try {
            JSONObject out = new JSONObject().put("pkg", json.optString("pkg")).put("nodes", slim);
            if (w > 0 && h > 0) out.put("width", w).put("height", h);
            return out.toString();
        } catch (Exception e) {
            return "{\"nodes\":[]}";
        }
    }

    private void cacheTvScreenSize(JSONObject uiJson) {
        if (uiJson == null) return;
        int w = uiJson.optInt("width", 0);
        int h = uiJson.optInt("height", 0);
        if (w > 0 && h > 0) {
            tvScreenWidth = w;
            tvScreenHeight = h;
        }
        String uiPkg = uiJson.optString("pkg", "").trim();
        if (!uiPkg.isEmpty()) currentFgPkg = uiPkg;
    }

    private static JSONObject findBestTrackNode(JSONObject uiJson, String query) {
        if (uiJson == null || uiJson.optBoolean("secure", false)) return null;
        JSONArray nodes = uiJson.optJSONArray("nodes");
        if (nodes == null || nodes.length() == 0) return null;
        String[] tokens = query.toLowerCase(Locale.US).replaceAll("[^a-z0-9 ]", " ").trim().split("\\s+");
        JSONObject best = null;
        int bestScore = 0;
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject n = nodes.optJSONObject(i);
            if (n == null) continue;
            int y = n.optInt("y", 0);
            if (y < 95) continue; // skip search bar at very top
            String txt = (n.optString("t", "") + " " + n.optString("d", "")).toLowerCase(Locale.US).trim();
            if (txt.isEmpty() || txt.equals("search") || txt.equals("clear")) continue;
            int score = 0;
            for (String tok : tokens) {
                if (tok.length() >= 2 && txt.contains(tok)) score += 3;
            }
            if (n.optBoolean("c", false)) score += 2;
            if (score > bestScore && score >= 3) {
                bestScore = score;
                best = n;
            }
        }
        return best;
    }

    private boolean isAppRunningOnTv(String targetPkg) {
        TvApi.ApiResponse hr = api.health();
        if (!hr.isOk() || hr.json == null) return false;
        JSONArray apps = hr.json.optJSONArray("runningApps");
        if (apps == null) return false;
        for (int i = 0; i < apps.length(); i++) {
            JSONObject app = apps.optJSONObject(i);
            if (app != null && targetPkg.equals(app.optString("pkg", ""))) return true;
        }
        return false;
    }

    private static boolean titleMatchesQuery(String title, String query) {
        if (title == null || title.isEmpty() || query == null) return false;
        String tl = title.toLowerCase(Locale.US);
        String[] toks = query.toLowerCase(Locale.US).replaceAll("[^a-z0-9 ]", " ").trim().split("\\s+");
        for (String tok : toks) {
            if (tok.length() >= 3 && !tok.equals("the") && !tok.equals("and") && !tok.equals("song")
                    && !tok.equals("music") && !tok.equals("from") && tl.contains(tok)) {
                return true;
            }
        }
        return false;
    }

    private JSONObject waitForSpotifyTrackStart(String prevTitle, boolean prevPlaying, String query,
                                                long[] waits, boolean matchSameTitle)
            throws InterruptedException {
        for (long w : waits) {
            Thread.sleep(w);
            TvApi.ApiResponse nr = api.nowPlaying();
            if (!nr.isOk() || nr.json == null) continue;
            String pkg = nr.json.optString("pkg", "");
            if (!pkg.contains("spotify")) continue;
            String title = nr.json.optString("title", "").trim();
            boolean playing = nr.json.optBoolean("playing", false) || nr.json.optBoolean("buffering", false);
            if (title.isEmpty()) continue;
            boolean changed = !title.equalsIgnoreCase(prevTitle);
            boolean started = playing && (!prevPlaying || changed || (matchSameTitle && titleMatchesQuery(title, query)));
            if (started || changed) return nr.json;
        }
        return null;
    }

    private static String formatSpotifyReply(JSONObject now, String fallbackQuery) {
        String title = now.optString("title", fallbackQuery).trim();
        String artist = now.optString("artist", "").trim();
        if (!artist.isEmpty() && !artist.equalsIgnoreCase(title)) {
            return "Playing " + title + " by " + artist + " on Spotify.";
        }
        return "Playing " + title + " on Spotify.";
    }

    private ExecOutcome executeAiActions(AiAssistant.Plan plan, StringBuilder stepsLog, String keySnapshot, boolean skipGetScreen) {
        StringBuilder extra = new StringBuilder();
        StringBuilder trace = new StringBuilder();
        boolean hadFailure = false;
        boolean screenUnreadable = false;
        String overrideReply = null;
        String nextScreenObs = null;
        boolean needRebootConfirm = false;
        long fastwayOpenedAtMs = 0L;
        safeFastExec(api::warmFast);
        JSONArray safeActions = AiAssistant.validateActions(plan.actions);
        for (int i = 0; i < safeActions.length(); i++) {
            JSONObject a = safeActions.optJSONObject(i);
            if (a == null) continue;
            String type = a.optString("type", "");
            String traceTag = type;
            try {
                switch (type) {
                    case "open_app": {
                        String app = a.optString("app");
                        traceTag = "open_app:" + app;
                        TvApi.ApiResponse r = api.openApp(app);
                        if (r.isOk() && app.toLowerCase(Locale.US).contains("fastway")) {
                            fastwayOpenedAtMs = SystemClock.elapsedRealtime();
                        }
                        appendStep(stepsLog, r.isOk() ? ("Opened " + app + " ✓") : (app + " failed"));
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, r.isOk(), r.isOk() ? null : r.message());
                        if (!r.isOk()) {
                            hadFailure = true;
                            extra.append(" (").append(r.message()).append(")");
                        }
                        break;
                    }
                    case "open_input": {
                        String name = a.optString("name", cctvRawInputName);
                        traceTag = "open_input:" + name;
                        TvApi.ApiResponse r = api.openInput(name);
                        if (!r.isOk() && UiKit.isHdmi3(name)) r = api.openInput("HDMI 3");
                        appendStep(stepsLog, r.isOk() ? (name + " ✓") : "Input failed");
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, r.isOk(), r.isOk() ? null : r.message());
                        if (!r.isOk()) hadFailure = true;
                        break;
                    }
                    case "tune_channel": {
                        int num = a.optInt("number", -1);
                        if (num <= 0) break;
                        traceTag = "tune_channel:" + num;
                        boolean justOpened = false;
                        long refLaunchMs = 0L;
                        if (fastwayOpenedAtMs > 0L) {
                            justOpened = true;
                            refLaunchMs = fastwayOpenedAtMs;
                        } else if (!fastwayActive) {
                            appendStep(stepsLog, "Opening Fastway…");
                            setAiStepStatus(stepsLog.toString());
                            TvApi.ApiResponse openRes = api.openApp("fastway");
                            if (!openRes.isOk()) {
                                appendStep(stepsLog, "Fastway failed");
                                setAiStepStatus(stepsLog.toString());
                                appendActionTrace(trace, traceTag, false, openRes.message());
                                hadFailure = true;
                                extra.append(" (").append(openRes.message()).append(")");
                                break;
                            }
                            justOpened = true;
                            fastwayOpenedAtMs = SystemClock.elapsedRealtime();
                            refLaunchMs = fastwayOpenedAtMs;
                        } else if (fastwayActiveSinceMs > 0L && SystemClock.elapsedRealtime() - fastwayActiveSinceMs < 14_500L) {
                            refLaunchMs = fastwayActiveSinceMs;
                        }
                        if (refLaunchMs > 0L && !waitForFastwayPlayerReady(refLaunchMs, justOpened, stepsLog)) {
                            appendActionTrace(trace, traceTag, false, "fastway_not_ready");
                            hadFailure = true;
                            break;
                        }
                        String digits = String.valueOf(num);
                        for (int j = 0; j < digits.length(); j++) {
                            api.key(String.valueOf(digits.charAt(j)), 1);
                            Thread.sleep(180);
                        }
                        Thread.sleep(250);
                        TvApi.ApiResponse okRes = api.key("ok", 1);
                        appendStep(stepsLog, "Ch " + digits + " ✓");
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, okRes.isOk(), okRes.isOk() ? null : okRes.message());
                        if (!okRes.isOk()) hadFailure = true;
                        final String ds = digits;
                        main.post(() -> {
                            channelBuf.setLength(0);
                            channelBuf.append(ds);
                            updateChannelPreviews();
                            main.removeCallbacks(clearChannelBuf);
                            main.postDelayed(clearChannelBuf, 2800);
                        });
                        break;
                    }
                    case "youtube_url": {
                        String u = a.optString("url");
                        traceTag = "youtube_url";
                        TvApi.ApiResponse yr = api.youtube(u);
                        appendStep(stepsLog, yr.isOk() ? "YouTube ✓" : "YouTube failed");
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, yr.isOk(), yr.isOk() ? null : yr.message());
                        if (!yr.isOk()) hadFailure = true;
                        break;
                    }
                    case "play_youtube":
                    case "youtube_search": {
                        String yq = a.optString("query").trim();
                        traceTag = "play_youtube:" + yq;
                        TvApi.YtResult yr = TvApi.resolveYoutubeVideo(yq);
                        if (yr != null) {
                            TvApi.ApiResponse r = api.youtube("https://www.youtube.com/watch?v=" + yr.videoId);
                            if (r.isOk()) {
                                appendStep(stepsLog, "YouTube ✓");
                                setAiStepStatus(stepsLog.toString());
                                appendActionTrace(trace, traceTag, true, null);
                                overrideReply = "Playing " + yr.title + " on YouTube.";
                                break;
                            }
                        }
                        TvApi.ApiResponse pr = api.playMedia("youtube", yq, null, true);
                        if (!pr.isOk()) {
                            api.openApp("youtube");
                            appendActionTrace(trace, traceTag, false, pr.message());
                            hadFailure = true;
                            extra.append(" Opened YouTube — search for ").append(yq).append(".");
                        } else {
                            appendActionTrace(trace, traceTag, true, null);
                        }
                        appendStep(stepsLog, "YouTube search ✓");
                        setAiStepStatus(stepsLog.toString());
                        break;
                    }
                    case "play_spotify": {
                        String sq = a.optString("query").trim();
                        traceTag = "play_spotify:" + sq;
                        String spUri = a.optString("uri", "").trim();
                        String spKind = a.optString("kind", "song").toLowerCase(Locale.US).trim();
                        boolean autoPlay = a.optBoolean("autoPlay", true);
                        boolean wasRunning = isAppRunningOnTv("com.spotify.tv.android");
                        String prevTitle = "";
                        boolean prevPlaying = false;
                        if (autoPlay) {
                            TvApi.ApiResponse before = api.nowPlaying();
                            if (before.isOk() && before.json != null) {
                                prevTitle = before.json.optString("title", "").trim();
                                prevPlaying = before.json.optBoolean("playing", false);
                            }
                        }
                        // Pass autoPlay=false to PhoneServer so it doesn't race with playpause on collection pages.
                        TvApi.ApiResponse pr = !spUri.isEmpty()
                                ? api.playMedia("spotify", "", spUri, false)
                                : api.playMedia("spotify", sq, null, false);
                        if (pr.isOk()) {
                            appendStep(stepsLog, !spUri.isEmpty() ? "Opened Spotify ✓" : "Spotify search ✓");
                            setAiStepStatus(stepsLog.toString());
                            if (!autoPlay) {
                                appendActionTrace(trace, traceTag, true, null);
                                overrideReply = "Opened Spotify search for " + sq + ".";
                                break;
                            }
                            // Direct collection/entity URI (e.g. Liked Songs): focus lands on big green Play button.
                            if (!spUri.isEmpty()) {
                                Thread.sleep(wasRunning ? 4000L : 10000L);
                                api.key("ok", 1);
                                JSONObject started = waitForSpotifyTrackStart(prevTitle, prevPlaying, sq,
                                        new long[]{2600L, 2200L}, false);
                                if (started != null) {
                                    appendStep(stepsLog, "Playing ✓");
                                    setAiStepStatus(stepsLog.toString());
                                    appendActionTrace(trace, traceTag, true, null);
                                    overrideReply = formatSpotifyReply(started, sq);
                                } else {
                                    appendStep(stepsLog, "Opened " + sq);
                                    setAiStepStatus(stepsLog.toString());
                                    appendActionTrace(trace, traceTag, false, "playback_unconfirmed");
                                    overrideReply = "Opened " + sq + " on Spotify — press OK once tracks finish loading.";
                                }
                                break;
                            }
                            // Warm Spotify renders search results in ~3s; cold launch takes ~10-15s on 1 GB TVs.
                            Thread.sleep(wasRunning ? 3000L : 10000L);
                            TvApi.ApiResponse ui = api.uiDump();
                            if (ui.isOk() && ui.json != null) {
                                cacheTvScreenSize(ui.json);
                            }
                            if (ui.isOk() && ui.json != null && !ui.json.optBoolean("secure", false)) {
                                JSONObject hit = findBestTrackNode(ui.json, sq);
                                if (hit != null) {
                                    api.tapScreen(hit.optInt("x"), hit.optInt("y"));
                                    JSONObject started = waitForSpotifyTrackStart(prevTitle, prevPlaying, sq,
                                            new long[]{2000L, 1200L}, true);
                                    if (started == null) {
                                        Thread.sleep("podcast".equals(spKind) ? 2600L : 600L);
                                        api.key("ok", 1);
                                        started = waitForSpotifyTrackStart(prevTitle, prevPlaying, sq,
                                                new long[]{2400L, 2000L}, false);
                                    }
                                    appendStep(stepsLog, "Playing ✓");
                                    setAiStepStatus(stepsLog.toString());
                                    appendActionTrace(trace, traceTag, started != null, started != null ? null : "unconfirmed");
                                    overrideReply = started != null
                                            ? formatSpotifyReply(started, sq)
                                            : ("Playing " + hit.optString("t", sq) + " on Spotify.");
                                    break;
                                }
                            }
                            boolean isPodcast = "podcast".equals(spKind) || "show".equals(spKind);
                            boolean isCollection = "playlist".equals(spKind) || "album".equals(spKind)
                                    || "artist".equals(spKind) || isPodcast;
                            JSONObject started = null;
                            for (int attempt = 0; attempt < 2; attempt++) {
                                if (attempt > 0) {
                                    appendStep(stepsLog, "Retrying Spotify…");
                                    setAiStepStatus(stepsLog.toString());
                                    api.playMedia("spotify", sq, null, false);
                                    Thread.sleep(3400L);
                                }
                                api.key("down", 1);
                                Thread.sleep(350L);
                                api.key("down", 1);
                                Thread.sleep(350L);
                                api.key("ok", 1);
                                started = waitForSpotifyTrackStart(prevTitle, prevPlaying, sq,
                                        new long[]{2000L, 1200L}, !isCollection);
                                if (started != null) break;
                                Thread.sleep(isPodcast ? 2600L : 600L);
                                api.key("ok", 1);
                                started = waitForSpotifyTrackStart(prevTitle, prevPlaying, sq,
                                        new long[]{2400L, 2000L}, false);
                                if (started != null) break;
                            }
                            if (started != null) {
                                appendStep(stepsLog, "Playing ✓");
                                setAiStepStatus(stepsLog.toString());
                                appendActionTrace(trace, traceTag, true, null);
                                overrideReply = formatSpotifyReply(started, sq);
                            } else {
                                appendStep(stepsLog, "Top result opened");
                                setAiStepStatus(stepsLog.toString());
                                appendActionTrace(trace, traceTag, false, "unconfirmed");
                                overrideReply = "Opened the top result for " + sq + " on Spotify.";
                            }
                            break;
                        }
                        if (pr.code == 404) {
                            TvApi.YtResult yr = TvApi.resolveYoutubeVideo(sq);
                            if (yr != null) {
                                TvApi.ApiResponse yrRes = api.youtube("https://www.youtube.com/watch?v=" + yr.videoId);
                                if (yrRes.isOk()) {
                                    appendStep(stepsLog, "YouTube fallback ✓");
                                    setAiStepStatus(stepsLog.toString());
                                    appendActionTrace(trace, traceTag, true, null);
                                    overrideReply = "Playing " + yr.title + " on YouTube (update TV launcher for direct Spotify tap).";
                                    break;
                                }
                            }
                            api.openApp("spotify");
                            appendActionTrace(trace, traceTag, false, "http_404");
                            overrideReply = "Opened Spotify (direct search activates once TV launcher is updated).";
                            break;
                        }
                        api.openApp("spotify");
                        appendActionTrace(trace, traceTag, false, pr.message());
                        hadFailure = true;
                        extra.append(" Opened Spotify.");
                        break;
                    }
                    case "play_media": {
                        String app = a.optString("app");
                        String mq = a.optString("query").trim();
                        traceTag = "play_media:" + app;
                        TvApi.ApiResponse pr = api.playMedia(app, mq, null, true);
                        appendStep(stepsLog, pr.isOk() ? (app + " ✓") : (app + " failed"));
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, pr.isOk(), pr.isOk() ? null : pr.message());
                        if (!pr.isOk()) {
                            hadFailure = true;
                            api.openApp(app);
                            extra.append(" Opened ").append(app).append(" — search for ").append(mq).append(".");
                        }
                        break;
                    }
                    case "get_screen": {
                        if (skipGetScreen) {
                            appendActionTrace(trace, "get_screen", true, null);
                            break;
                        }
                        TvApi.ApiResponse ui = api.uiDump();
                        if (ui.isOk() && ui.json != null) {
                            cacheTvScreenSize(ui.json);
                            if (isScreenUnreadable(ui.json)) {
                                screenUnreadable = true;
                                String reason = ui.json.optBoolean("secure", false) ? "secure_screen" : "sparse_nodes";
                                appendActionTrace(trace, "get_screen", true, null);
                                nextScreenObs = unreadableScreenObs(ui.json, reason);
                            } else {
                                appendActionTrace(trace, "get_screen", true, null);
                                nextScreenObs = compactUiObs(ui.json);
                            }
                        } else {
                            appendActionTrace(trace, "get_screen", false, ui.message());
                            extra.append(" (Screen reading needs the updated TV launcher.)");
                        }
                        break;
                    }
                    case "tap": {
                        int tx = a.optInt("x", -1), ty = a.optInt("y", -1);
                        traceTag = "tap:" + tx + "," + ty;
                        if (tx >= 0 && ty >= 0) {
                            TvApi.ApiResponse tr = api.tapScreen(tx, ty);
                            appendStep(stepsLog, tr.isOk() ? "Tapped TV ✓" : "Tap failed");
                            setAiStepStatus(stepsLog.toString());
                            appendActionTrace(trace, traceTag, tr.isOk(), tr.isOk() ? null : tr.message());
                            if (!tr.isOk()) hadFailure = true;
                        }
                        break;
                    }
                    case "setting": {
                        String sk = a.optString("key");
                        String sv = a.optString("value", "1");
                        traceTag = "setting:" + sk + "=" + sv;
                        TvApi.ApiResponse sr = api.tvSetting(sk, sv);
                        if (sr.isOk() && "sleep_timer".equals(sk)) {
                            int mins = 0;
                            try { mins = Integer.parseInt(sv); } catch (NumberFormatException ignored) {}
                            sleepTimerEndMs = mins > 0 ? (System.currentTimeMillis() + mins * 60_000L) : 0L;
                        }
                        appendStep(stepsLog, sr.isOk() ? (sk.replace('_', ' ') + " ✓") : "Setting needs TV update");
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, sr.isOk(), sr.isOk() ? null : sr.message());
                        if (!sr.isOk()) {
                            hadFailure = true;
                            extra.append(" (Update TV launcher for ").append(sk.replace('_', ' ')).append(".)");
                        }
                        break;
                    }
                    case "volume": {
                        int v = Math.max(0, Math.min(volMax, a.optInt("value", 10)));
                        traceTag = "volume:" + v;
                        TvApi.ApiResponse r = api.volumeSet(v);
                        if (r.isOk() && r.json != null) main.post(() -> applyVolumeState(r.json));
                        appendStep(stepsLog, r.isOk() ? ("Vol " + v + " ✓") : "Volume failed");
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, r.isOk(), r.isOk() ? null : r.message());
                        if (!r.isOk()) hadFailure = true;
                        break;
                    }
                    case "volume_delta": {
                        int d = a.optInt("delta", 5);
                        TvApi.ApiResponse cur = api.getJson("/api/volume");
                        int v = cur.isOk() && cur.json != null ? cur.json.optInt("volume", 10) : (lastVol >= 0 ? lastVol : 10);
                        int next = Math.max(0, Math.min(volMax, v + d));
                        traceTag = "volume_delta:" + d;
                        TvApi.ApiResponse r = api.volumeSet(next);
                        if (r.isOk() && r.json != null) main.post(() -> applyVolumeState(r.json));
                        appendStep(stepsLog, r.isOk() ? ("Vol " + next + " ✓") : "Volume failed");
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, r.isOk(), r.isOk() ? null : r.message());
                        if (!r.isOk()) hadFailure = true;
                        break;
                    }
                    case "mute": {
                        boolean m = a.optBoolean("mute", true);
                        traceTag = "mute:" + m;
                        TvApi.ApiResponse r = api.postJson("/api/volume?mute=" + (m ? "1" : "0"), null);
                        if (r.isOk() && r.json != null) main.post(() -> applyVolumeState(r.json));
                        appendStep(stepsLog, r.isOk() ? (m ? "Muted ✓" : "Unmuted ✓") : "Mute failed");
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, r.isOk(), r.isOk() ? null : r.message());
                        if (!r.isOk()) hadFailure = true;
                        break;
                    }
                    case "key": {
                        String k = a.optString("k");
                        int n = Math.max(1, Math.min(10, a.optInt("n", 1)));
                        traceTag = "key:" + k + (n > 1 ? ("x" + n) : "");
                        TvApi.ApiResponse r = api.key(k, n);
                        appendStep(stepsLog, r.isOk() ? (k + " ✓") : (k + " failed"));
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, r.isOk(), r.isOk() ? null : r.message());
                        if (!r.isOk()) hadFailure = true;
                        break;
                    }
                    case "type": {
                        traceTag = "type";
                        TvApi.ApiResponse r = api.text(a.optString("text"));
                        appendStep(stepsLog, r.isOk() ? "Typed ✓" : "Type failed");
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, r.isOk(), r.isOk() ? null : r.message());
                        if (!r.isOk()) hadFailure = true;
                        break;
                    }
                    case "home": {
                        traceTag = "home";
                        TvApi.ApiResponse r = api.home();
                        appendStep(stepsLog, r.isOk() ? "Home ✓" : "Home failed");
                        setAiStepStatus(stepsLog.toString());
                        appendActionTrace(trace, traceTag, r.isOk(), r.isOk() ? null : r.message());
                        if (!r.isOk()) hadFailure = true;
                        break;
                    }
                    case "fix": {
                        String act = a.optString("action");
                        if ("caches".equals(act) || "kill".equals(act) || "restart_launcher".equals(act)) {
                            traceTag = "fix:" + act;
                            TvApi.ApiResponse r = api.fix(act, null);
                            appendStep(stepsLog, r.isOk() ? (act.replace('_', ' ') + " ✓") : "Fix failed");
                            setAiStepStatus(stepsLog.toString());
                            appendActionTrace(trace, traceTag, r.isOk(), r.isOk() ? null : r.message());
                            if (!r.isOk()) hadFailure = true;
                        }
                        break;
                    }
                    case "confirm_reboot":
                        needRebootConfirm = true;
                        appendActionTrace(trace, "confirm_reboot", true, null);
                        break;
                    case "health": {
                        TvApi.ApiResponse r = api.health();
                        appendActionTrace(trace, "health", r.isOk(), r.isOk() ? null : r.message());
                        if (r.isOk() && r.json != null) {
                            long freeRam = r.json.optLong("memAvailMb", 0);
                            long totalRam = r.json.optLong("memTotalMb", 0);
                            long freeSt = r.json.optLong("storageAvailMb", 0);
                            return new ExecOutcome(freeRam + " MB RAM free out of " + totalRam + " MB, and "
                                    + formatMb(freeSt) + " storage free.", null, trace.toString(), false);
                        }
                        return new ExecOutcome("Can't reach the TV right now.", null, trace.toString(), true);
                    }
                    case "now_playing": {
                        TvApi.ApiResponse r = api.nowPlaying();
                        appendActionTrace(trace, "now_playing", r.isOk(), r.isOk() ? null : r.message());
                        if (r.isOk() && r.json != null) {
                            if (r.json.optBoolean("active", false)) {
                                String t = r.json.optString("title");
                                String art = r.json.optString("artist");
                                String app = r.json.optString("app");
                                String by = (art != null && !art.isEmpty()) ? (" by " + art) : "";
                                return new ExecOutcome("Playing " + t + by + " on " + app + ".", null, trace.toString(), false);
                            }
                            return new ExecOutcome("Nothing is playing right now.", null, trace.toString(), false);
                        }
                        return new ExecOutcome("Can't reach the TV right now.", null, trace.toString(), true);
                    }
                    case "wait_ms":
                        Thread.sleep(Math.max(100, Math.min(3500, a.optInt("ms", 800))));
                        appendActionTrace(trace, "wait_ms", true, null);
                        break;
                }
            } catch (Exception e) {
                String errMsg = e.getMessage() != null && !e.getMessage().trim().isEmpty()
                        ? e.getMessage().trim() : e.getClass().getSimpleName();
                appendActionTrace(trace, traceTag, false, errMsg);
                hadFailure = true;
                appendStep(stepsLog, type + " err");
                setAiStepStatus(stepsLog.toString());
            }
        }
        if (needRebootConfirm) {
            main.post(() -> RoxTheme.alert(MainActivity.this)
                    .setTitle("Reboot the TV?")
                    .setMessage("Rox requested a TV reboot. Confirm to restart.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Reboot", (d, w) -> applyHealthFix("reboot", null, "Rebooting TV…"))
                    .show());
        }
        return new ExecOutcome((overrideReply != null ? overrideReply : plan.reply) + extra,
                nextScreenObs, trace.toString(), hadFailure, screenUnreadable);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(float v) {
        return UiKit.dp(this, v);
    }

    private static FrameLayout.LayoutParams matchParent() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }
}
