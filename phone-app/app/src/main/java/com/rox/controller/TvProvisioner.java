package com.rox.controller;

import android.content.Context;
import android.content.res.AssetManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * End-to-end Android TV provisioner over ADB.
 *
 * <p>Uses hybrid artifact delivery: tries verified GitHub Releases assets first
 * (requiring HTTPS and SHA-256 verification), and automatically falls back to
 * {@code assets/tv-bundle/} with {@code manifest.json} SHA-256 verification when offline,
 * rate-limited, unreachable, or on checksum mismatch.
 */
public final class TvProvisioner {
    public static final String GITHUB_LATEST_RELEASE_URL =
            "https://api.github.com/repos/gabruu-saini/Rox-Controller/releases/latest";
    public static final String MROWSER_LATEST_RELEASE_URL =
            "https://api.github.com/repos/m-salehi-v/mrowser/releases/latest";
    public static final String KODI_RELEASES_BASE_URL =
            "https://mirrors.kodi.tv/releases/android/";
    public static final String BUNDLE_ASSET_DIR = "tv-bundle";
    public static final String BUNDLE_MANIFEST_ASSET = "tv-bundle/manifest.json";
    public static final String TV_PKG = "com.rox.controller.tv";
    public static final String TV_HOME_ACTIVITY = "com.rox.controller.tv/.HomeActivity";
    public static final String REMOTE_TVD_PATH = "/data/local/tmp/tvd";
    public static final String REMOTE_TVD_NEW_PATH = "/data/local/tmp/tvd.new";
    public static final String REMOTE_RUNTIME_CONFIG_PATH = "/data/local/tmp/rox_runtime_config.json";
    public static final int TV_HTTP_PORT = 8080;

    private static final int TOTAL_STEPS = 6;
    private static final long MAX_APK_BYTES = 64L * 1024L * 1024L;
    private static final long MAX_OPTIONAL_APK_BYTES = 160L * 1024L * 1024L;
    private static final long MAX_TVD_BYTES = 16L * 1024L * 1024L;
    private static final int MAX_TEXT_BYTES = 64 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final String USER_AGENT = "RoxController/" + BuildConfig.VERSION_NAME + " (Android)";

    private static final Pattern HEX64 = Pattern.compile("(?i)\\b([0-9a-f]{64})\\b");
    private static final Pattern SHA_LINE = Pattern.compile("(?i)^([0-9a-f]{64})\\s+\\*?([^\\s]+)$");
    private static final Pattern HDMI_PORT_PAT = Pattern.compile("(?i)hdmi[_\\s-]*(\\d+)|port\\s*[=:]\\s*(\\d+)");
    private static final Pattern VERSION_NAME_PAT = Pattern.compile("versionName=([^\\s]+)");
    private static final Pattern KODI_APK_HREF_PAT =
            Pattern.compile("(?i)href=\"(kodi-(\\d+)\\.(\\d+)(?:\\.(\\d+))?-[^\"]*\\.apk)\"");

    private static final Map<String, String> KNOWN_APP_LABELS = buildKnownLabels();

    private final File tempDir;
    private volatile boolean cancelled;

    public TvProvisioner() {
        this.tempDir = null;
    }

    public TvProvisioner(Context context) {
        this.tempDir = context == null ? null : context.getApplicationContext().getCacheDir();
    }

    public void cancel() {
        cancelled = true;
    }

    public void resetCancel() {
        cancelled = false;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public interface ProgressListener {
        void onStep(int stepIdx, int totalSteps, String title, String detail, int percent);

        void onLog(String line);
    }

    /** Compact representation of an installed TV app. */
    public static final class AppEntry {
        public final String pkg;
        public final String label;
        public final boolean isSystem;
        public final boolean isEnabled;

        public AppEntry(String pkg, String label, boolean isSystem, boolean isEnabled) {
            this.pkg = pkg == null ? "" : pkg;
            this.label = label == null ? "" : label;
            this.isSystem = isSystem;
            this.isEnabled = isEnabled;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("pkg", pkg);
                o.put("label", label);
                o.put("isSystem", isSystem);
                o.put("isEnabled", isEnabled);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    /** Raw hardware, settings, HDMI input, and app inventory captured from the TV over ADB. */
    public static final class TvSnapshot {
        public final String model;
        public final String manufacturer;
        public final String abi;
        public final int sdkInt;
        public final String androidRelease;
        public final int ramTotalMb;
        public final int ramAvailMb;
        public final int storageFreeMb;
        public final List<AppEntry> apps;
        public final List<String> hdmiInputs;
        public final String animWindow;
        public final String animTransition;
        public final String animAnimator;
        public final String privateDnsMode;
        public final String privateDnsSpecifier;
        public final String homePkg;

        public TvSnapshot(
                String model,
                String manufacturer,
                String abi,
                int sdkInt,
                String androidRelease,
                int ramTotalMb,
                int ramAvailMb,
                int storageFreeMb,
                List<AppEntry> apps,
                List<String> hdmiInputs,
                String animWindow,
                String animTransition,
                String animAnimator,
                String privateDnsMode,
                String privateDnsSpecifier,
                String homePkg) {
            this.model = safe(model);
            this.manufacturer = safe(manufacturer);
            this.abi = safe(abi);
            this.sdkInt = sdkInt;
            this.androidRelease = safe(androidRelease);
            this.ramTotalMb = ramTotalMb;
            this.ramAvailMb = ramAvailMb;
            this.storageFreeMb = storageFreeMb;
            this.apps = apps == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(apps));
            this.hdmiInputs = hdmiInputs == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(hdmiInputs));
            this.animWindow = safe(animWindow);
            this.animTransition = safe(animTransition);
            this.animAnimator = safe(animAnimator);
            this.privateDnsMode = safe(privateDnsMode);
            this.privateDnsSpecifier = safe(privateDnsSpecifier);
            this.homePkg = safe(homePkg);
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("model", model);
                o.put("manufacturer", manufacturer);
                o.put("abi", abi);
                o.put("sdkInt", sdkInt);
                o.put("androidRelease", androidRelease);
                o.put("ramTotalMb", ramTotalMb);
                o.put("ramAvailMb", ramAvailMb);
                o.put("storageFreeMb", storageFreeMb);
                o.put("homePkg", homePkg);
                o.put("animWindow", animWindow);
                o.put("animTransition", animTransition);
                o.put("animAnimator", animAnimator);
                o.put("privateDnsMode", privateDnsMode);
                o.put("privateDnsSpecifier", privateDnsSpecifier);
                JSONArray appArr = new JSONArray();
                for (AppEntry a : apps) {
                    appArr.put(a.toJson());
                }
                o.put("apps", appArr);
                JSONArray hdmiArr = new JSONArray();
                for (String h : hdmiInputs) {
                    hdmiArr.put(h);
                }
                o.put("hdmiInputs", hdmiArr);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    /** Structured outcome of a full provisioning run. */
    public static final class ProvisionResult {
        public final boolean ok;
        public final String error;
        public final String hint;
        public final String abi;
        public final int sdkInt;
        public final String tvModel;
        public final int ramMb;
        public final String artifactSource;
        public final boolean tvdRunning;
        public final String launcherVersion;
        public final boolean healthOk;
        public final TvSnapshot snapshot;

        public ProvisionResult(
                boolean ok,
                String error,
                String hint,
                String abi,
                int sdkInt,
                String tvModel,
                int ramMb,
                String artifactSource,
                boolean tvdRunning,
                String launcherVersion,
                boolean healthOk,
                TvSnapshot snapshot) {
            this.ok = ok;
            this.error = safe(error);
            this.hint = safe(hint);
            this.abi = safe(abi);
            this.sdkInt = sdkInt;
            this.tvModel = safe(tvModel);
            this.ramMb = ramMb;
            this.artifactSource = safe(artifactSource);
            this.tvdRunning = tvdRunning;
            this.launcherVersion = safe(launcherVersion);
            this.healthOk = healthOk;
            this.snapshot = snapshot;
        }

        static ProvisionResult fail(String error, String hint, String abi, int sdkInt, String tvModel, int ramMb) {
            return new ProvisionResult(false, error, hint, abi, sdkInt, tvModel, ramMb, "", false, "", false, null);
        }
    }

    static final class ArtifactBundle {
        final File apkFile;
        final File tvdFile;
        final String source; // "github", "bundled", or "mixed"
        final String version;

        ArtifactBundle(File apkFile, File tvdFile, String source, String version) {
            this.apkFile = apkFile;
            this.tvdFile = tvdFile;
            this.source = source;
            this.version = safe(version);
        }
    }

    private static final class ReleaseAsset {
        final String name;
        final String url;
        final long size;

        ReleaseAsset(String name, String url, long size) {
            this.name = name;
            this.url = url;
            this.size = size;
        }
    }

    /** Runs the full 6-step ADB provisioning pipeline against the target TV. */
    public ProvisionResult provision(Context c, AdbTransport adb, ProgressListener listener) {
        if (c == null || adb == null) {
            return ProvisionResult.fail(
                    "Setup could not start due to missing context or ADB transport.",
                    "Restart the setup wizard and try again.",
                    "", 0, "", 0);
        }
        Context appCtx = c.getApplicationContext();
        String abi = "";
        int sdkInt = 0;
        String tvModel = "";
        int ramMb = 0;

        try {
            // Step 1: Connecting ADB
            checkCancelled();
            emitStep(listener, 0, "Connecting ADB", "Opening " + adb.transportName() + "...", 8);
            emitLog(listener, "Connecting to " + adb.transportName());
            try {
                adb.connect(5_000, 30_000);
            } catch (AdbTransport.AdbAuthException e) {
                emitLog(listener, "ADB authorization failed: " + e.getMessage());
                return ProvisionResult.fail(e.getMessage(), e.hint, abi, sdkInt, tvModel, ramMb);
            } catch (IOException e) {
                emitLog(listener, "ADB connection failed: " + e.getMessage());
                return ProvisionResult.fail(
                        e.getMessage(),
                        "Confirm the TV and phone are on the same Wi-Fi and ADB debugging is enabled on port "
                                + adb.getPort() + ".",
                        abi, sdkInt, tvModel, ramMb);
            }
            emitLog(listener, "ADB connected.");

            // Step 2: Detecting TV Hardware
            checkCancelled();
            emitStep(listener, 1, "Detecting TV Hardware", "Reading CPU ABI, Android version, and memory...", 20);
            TvSnapshot baseHw = readHardwareAndSettings(adb, listener);
            abi = baseHw.abi;
            sdkInt = baseHw.sdkInt;
            tvModel = baseHw.model;
            ramMb = baseHw.ramTotalMb;

            String tvdAssetName = resolveTvdBinaryName(abi);
            boolean skipTvdForX86 = false;
            if (tvdAssetName == null) {
                if (isX86Abi(abi)) {
                    skipTvdForX86 = true;
                    emitLog(listener, "Detected " + abi + " (emulator/x86) — skipping ARM tvd binary; launcher HTTP (:8080) fallback will be used.");
                } else {
                    return ProvisionResult.fail(
                            "Unsupported TV CPU architecture: " + (abi.isEmpty() ? "unknown" : abi),
                            "Rox Controller TV currently supports arm64-v8a and armeabi-v7a Android TVs.",
                            abi, sdkInt, tvModel, ramMb);
                }
            }
            emitLog(listener, "Detected " + (tvModel.isEmpty() ? "Android TV" : tvModel)
                    + " | Android " + (baseHw.androidRelease.isEmpty() ? "API " + sdkInt : baseHw.androidRelease)
                    + " | ABI " + abi + " | RAM " + ramMb + " MB");

            // Step 3: Fetching TV Artifacts (Hybrid GitHub -> bundled assets fallback)
            checkCancelled();
            emitStep(listener, 2, "Fetching TV Artifacts", "Checking latest verified release...", 36);
            ArtifactBundle bundle = resolveArtifacts(appCtx, tvdAssetName, listener);
            emitLog(listener, "Using " + bundle.source + " artifacts"
                    + (bundle.version.isEmpty() ? "" : " (v" + bundle.version + ")") + ".");

            // Step 4: Deploying tvd (ARM TVs only; skipped on x86/x86_64 emulators)
            checkCancelled();
            if (skipTvdForX86 || bundle.tvdFile == null) {
                emitStep(listener, 3, "Deploying tvd", "Skipped on " + abi + " (using HTTP :8080 fallback)...", 58);
                emitLog(listener, "Skipping ARM tvd deployment on " + abi + ".");
            } else {
                emitStep(listener, 3, "Deploying tvd", "Pushing " + tvdAssetName + " and running selftest...", 58);
                deployTvd(adb, bundle.tvdFile, listener);
            }

            // Step 5: Installing Launcher
            checkCancelled();
            emitStep(listener, 4, "Installing Launcher", "Installing Rox Controller TV (keeping existing data)...", 76);
            String installedVersion = installLauncher(adb, bundle.apkFile, bundle.version, listener);

            // Step 6: Starting & Verifying
            checkCancelled();
            emitStep(listener, 5, "Starting & Verifying", "Launching home screen and checking health...", 90);
            amStartLauncher(adb, listener);

            boolean tvdRunning = false;
            boolean healthOk = false;
            for (int i = 0; i < 10; i++) {
                checkCancelled();
                if (!skipTvdForX86 && !tvdRunning) {
                    tvdRunning = checkTvdRunning(adb);
                }
                if (!healthOk) {
                    healthOk = checkLauncherHttp(adb.getHost(), TV_HTTP_PORT);
                }
                if ((skipTvdForX86 || tvdRunning) && healthOk) {
                    break;
                }
                sleepQuietly(1_000);
            }
            emitLog(listener, "tvd running: " + tvdRunning + " | HTTP server reachable: " + healthOk);

            TvSnapshot fullSnapshot = inspectTv(adb, listener);
            if (!fullSnapshot.abi.isEmpty()) abi = fullSnapshot.abi;
            if (fullSnapshot.sdkInt > 0) sdkInt = fullSnapshot.sdkInt;
            if (!fullSnapshot.model.isEmpty()) tvModel = fullSnapshot.model;
            if (fullSnapshot.ramTotalMb > 0) ramMb = fullSnapshot.ramTotalMb;

            String hint = "";
            if (!tvdRunning && !healthOk) {
                hint = "Launcher installed, but neither tvd nor port 8080 responded yet. Give the TV a few seconds or restart the TV.";
            } else if (!skipTvdForX86 && !tvdRunning) {
                hint = "Launcher is up, but tvd is still starting. Open Rox Controller TV on the TV to trigger startup.";
            } else if (!healthOk) {
                hint = "tvd is running, but port 8080 didn't answer yet. Check TV Wi-Fi or reopen Rox Controller TV.";
            }

            emitStep(listener, 5, "Starting & Verifying", "Setup complete.", 100);
            return new ProvisionResult(
                    true, "", hint, abi, sdkInt, tvModel, ramMb,
                    bundle.source, tvdRunning, installedVersion, healthOk, fullSnapshot);
        } catch (CancelledException e) {
            emitLog(listener, "Provisioning cancelled.");
            return ProvisionResult.fail(
                    "Setup was cancelled.",
                    "Tap Retry whenever you're ready to continue.",
                    abi, sdkInt, tvModel, ramMb);
        } catch (Exception e) {
            String msg = safeMsg(e);
            emitLog(listener, "Provisioning error: " + msg);
            return ProvisionResult.fail(
                    msg,
                    "Check TV network stability, free storage, and ADB debugging, then retry.",
                    abi, sdkInt, tvModel, ramMb);
        }
    }

    /**
     * Collects hardware info, animation/DNS settings, installed packages, and HDMI inputs over ADB.
     * Safe to invoke independently before personalization; never throws.
     */
    public TvSnapshot inspectTv(AdbTransport adb, ProgressListener listener) {
        if (adb == null) {
            return emptySnapshot();
        }
        TvSnapshot base = readHardwareAndSettings(adb, listener);
        List<AppEntry> apps = listInstalledApps(adb, listener);
        List<String> hdmi = listHdmiInputs(adb, listener);
        return new TvSnapshot(
                base.model,
                base.manufacturer,
                base.abi,
                base.sdkInt,
                base.androidRelease,
                base.ramTotalMb,
                base.ramAvailMb,
                base.storageFreeMb,
                apps,
                hdmi,
                base.animWindow,
                base.animTransition,
                base.animAnimator,
                base.privateDnsMode,
                base.privateDnsSpecifier,
                base.homePkg);
    }

    /**
     * Writes {@code json} to a temporary file in {@code cacheDir} (or system tmpdir if no Context
     * was provided), pushes it to {@value #REMOTE_RUNTIME_CONFIG_PATH}, and sets mode {@code 644}.
     */
    public void pushStagingRuntimeConfig(AdbTransport adb, String json) throws IOException {
        if (adb == null) {
            throw new IOException("ADB transport is required to push runtime config.");
        }
        if (json == null) {
            throw new IOException("Runtime config JSON must not be null.");
        }
        File dir = (tempDir != null && (tempDir.isDirectory() || tempDir.mkdirs())) ? tempDir : null;
        File tmp = File.createTempFile("rox_runtime_cfg_", ".json", dir);
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(json.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            adb.push(tmp, REMOTE_RUNTIME_CONFIG_PATH);
            AdbTransport.ShellResult chmod = adb.shell("chmod 644 '" + REMOTE_RUNTIME_CONFIG_PATH + "'");
            if (!chmod.isOk()) {
                throw new IOException("Could not chmod runtime config: " + chmod.combined());
            }
        } finally {
            safeDelete(tmp);
        }
    }

    /** Verifies a file's SHA-256 digest matches {@code expectedHex} (64 hex chars, constant-time). */
    public static boolean verifySha256(File file, String expectedHex) {
        if (file == null || !file.isFile() || expectedHex == null) {
            return false;
        }
        String cleanExpected = expectedHex.trim().toLowerCase(Locale.US);
        if (cleanExpected.length() != 64 || !isHexString(cleanExpected)) {
            return false;
        }
        try {
            String actual = sha256Hex(file);
            return MessageDigest.isEqual(
                    actual.getBytes(StandardCharsets.US_ASCII),
                    cleanExpected.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            return false;
        }
    }

    public static String sha256Hex(File file) throws IOException {
        if (file == null || !file.isFile()) {
            throw new IOException("File does not exist for SHA-256 check.");
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16 * 1024];
            try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            byte[] digest = md.digest();
            char[] hex = new char[digest.length * 2];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xff;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0f];
            }
            return new String(hex);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("SHA-256 calculation failed: " + safeMsg(e), e);
        }
    }

    // ------------------------------------------------------------ hybrid artifact resolution

    ArtifactBundle resolveArtifacts(Context ctx, String tvdAssetName, ProgressListener listener)
            throws IOException, CancelledException {
        File cacheDir = new File(ctx.getFilesDir(), "tv_cache");
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) {
            throw new IOException("Unable to create local artifact cache directory.");
        }

        File apkFile = null;
        File tvdFile = null;
        String apkSource = "";
        String tvdSource = "";
        String version = "";

        // 1) Try GitHub Releases latest with strict HTTPS + SHA-256 verification.
        try {
            ArtifactBundle gh = tryFetchFromGitHub(cacheDir, tvdAssetName, listener);
            if (gh != null) {
                if (gh.apkFile != null) {
                    apkFile = gh.apkFile;
                    apkSource = "github";
                }
                if (gh.tvdFile != null) {
                    tvdFile = gh.tvdFile;
                    tvdSource = "github";
                }
                if (!gh.version.isEmpty()) {
                    version = gh.version;
                }
            }
        } catch (CancelledException e) {
            throw e;
        } catch (Exception e) {
            emitLog(listener, "GitHub release unavailable (" + safeMsg(e) + "); falling back to bundled assets.");
        }

        // 2) Fallback to offline assets/tv-bundle/ for any missing artifact.
        boolean needTvd = (tvdAssetName != null && !tvdAssetName.isEmpty());
        if (apkFile == null || (needTvd && tvdFile == null)) {
            checkCancelled();
            emitStep(listener, 2, "Fetching TV Artifacts", "Loading offline bundled TV files...", 44);
            ArtifactBundle bundled = loadFromBundleAssets(ctx.getAssets(), cacheDir, tvdAssetName,
                    apkFile == null, needTvd && tvdFile == null, listener);
            if (apkFile == null && bundled.apkFile != null) {
                apkFile = bundled.apkFile;
                apkSource = "bundled";
            }
            if (needTvd && tvdFile == null && bundled.tvdFile != null) {
                tvdFile = bundled.tvdFile;
                tvdSource = "bundled";
            }
            if (version.isEmpty() && !bundled.version.isEmpty()) {
                version = bundled.version;
            }
        }

        if (apkFile == null || (needTvd && tvdFile == null)) {
            throw new IOException(
                    "Could not obtain verified TV artifacts from GitHub Releases or bundled app assets. "
                            + "Connect to the internet or rebuild with scripts/bundle-tv-assets.sh.");
        }

        String combinedSource = !needTvd ? apkSource : (apkSource.equals(tvdSource) ? apkSource : "mixed");
        return new ArtifactBundle(apkFile, tvdFile, combinedSource, version);
    }

    private ArtifactBundle tryFetchFromGitHub(File cacheDir, String tvdAssetName, ProgressListener listener)
            throws IOException, CancelledException {
        emitLog(listener, "Checking GitHub latest release...");
        String jsonStr = httpGetText(GITHUB_LATEST_RELEASE_URL, MAX_TEXT_BYTES * 4, "application/vnd.github+json");
        JSONObject release;
        try {
            release = new JSONObject(jsonStr);
        } catch (Exception e) {
            throw new IOException("Invalid JSON from GitHub Releases API.", e);
        }

        String tag = release.optString("tag_name", "").replaceFirst("^v", "");
        String body = release.optString("body", "");
        JSONArray assetsArr = release.optJSONArray("assets");
        if (assetsArr == null || assetsArr.length() == 0) {
            throw new IOException("Latest GitHub release has no downloadable assets.");
        }

        List<ReleaseAsset> assets = new ArrayList<>();
        ReleaseAsset checksumAsset = null;
        ReleaseAsset apkAsset = null;
        ReleaseAsset tvdAsset = null;
        for (int i = 0; i < assetsArr.length(); i++) {
            JSONObject a = assetsArr.optJSONObject(i);
            if (a == null) continue;
            String name = a.optString("name", "");
            String url = a.optString("browser_download_url", "");
            long size = a.optLong("size", 0);
            if (name.isEmpty() || url.isEmpty() || !isSafeAssetName(name)) continue;
            ReleaseAsset ra = new ReleaseAsset(name, url, size);
            assets.add(ra);
            String lower = name.toLowerCase(Locale.US);
            if (lower.equals("sha256sums") || lower.equals("sha256sums.txt")) {
                checksumAsset = ra;
            } else if (lower.startsWith("roxcontrollertv") && lower.endsWith(".apk")) {
                apkAsset = ra;
            } else if (name.equals(tvdAssetName)) {
                tvdAsset = ra;
            }
        }

        Map<String, String> checksums = new HashMap<>(parseChecksumsFromText(body));
        if (checksumAsset != null && isAllowedGitHubUrl(checksumAsset.url)) {
            try {
                String sumText = httpGetText(checksumAsset.url, MAX_TEXT_BYTES, "text/plain");
                checksums.putAll(parseChecksumsFromText(sumText));
            } catch (Exception e) {
                emitLog(listener, "Could not fetch SHA256SUMS asset: " + safeMsg(e));
            }
        }

        File verifiedApk = null;
        File verifiedTvd = null;

        if (apkAsset != null) {
            String expected = lookupChecksum(checksums, apkAsset.name);
            if (expected != null && isAllowedGitHubUrl(apkAsset.url)) {
                verifiedApk = downloadAndVerify(apkAsset, expected, new File(cacheDir, apkAsset.name),
                        MAX_APK_BYTES, "APK", listener, 38, 44);
            } else {
                emitLog(listener, "Skipping GitHub APK (missing verified SHA-256 or untrusted URL).");
            }
        }

        if (tvdAsset != null) {
            String expected = lookupChecksum(checksums, tvdAsset.name);
            if (expected != null && isAllowedGitHubUrl(tvdAsset.url)) {
                verifiedTvd = downloadAndVerify(tvdAsset, expected, new File(cacheDir, tvdAsset.name),
                        MAX_TVD_BYTES, "tvd", listener, 44, 48);
            } else {
                emitLog(listener, "Skipping GitHub tvd (missing verified SHA-256 or untrusted URL).");
            }
        }

        if (verifiedApk == null && verifiedTvd == null) {
            throw new IOException("No checksum-verified GitHub release artifacts available.");
        }
        return new ArtifactBundle(verifiedApk, verifiedTvd, "github", tag);
    }

    private ArtifactBundle loadFromBundleAssets(
            AssetManager am,
            File cacheDir,
            String tvdAssetName,
            boolean needApk,
            boolean needTvd,
            ProgressListener listener) throws IOException, CancelledException {
        if (am == null) {
            throw new IOException("App asset manager is unavailable.");
        }
        String manifestText;
        try (InputStream in = am.open(BUNDLE_MANIFEST_ASSET)) {
            manifestText = readUtf8Limited(in, MAX_TEXT_BYTES);
        } catch (IOException e) {
            throw new IOException("No offline TV bundle found in app assets (missing " + BUNDLE_MANIFEST_ASSET + ").", e);
        }

        JSONObject manifest;
        try {
            manifest = new JSONObject(manifestText);
        } catch (Exception e) {
            throw new IOException("Offline TV bundle manifest.json is corrupted.", e);
        }

        String version = manifest.optString("version", "");
        JSONObject files = manifest.optJSONObject("files");
        if (files == null) {
            throw new IOException("Offline TV bundle manifest.json is missing 'files'.");
        }

        File apkFile = needApk ? extractBundledFile(am, files, "RoxControllerTV.apk", cacheDir, MAX_APK_BYTES, listener) : null;
        File tvdFile = needTvd ? extractBundledFile(am, files, tvdAssetName, cacheDir, MAX_TVD_BYTES, listener) : null;
        return new ArtifactBundle(apkFile, tvdFile, "bundled", version);
    }

    private File extractBundledFile(
            AssetManager am,
            JSONObject files,
            String name,
            File cacheDir,
            long maxBytes,
            ProgressListener listener) throws IOException, CancelledException {
        if (!isSafeAssetName(name)) {
            throw new IOException("Unsafe bundled asset name: " + name);
        }
        JSONObject meta = files.optJSONObject(name);
        if (meta == null) {
            throw new IOException("Offline bundle missing entry for " + name + ".");
        }
        String expectedSha = meta.optString("sha256", "").trim().toLowerCase(Locale.US);
        long expectedSize = meta.optLong("size", -1);
        if (expectedSha.length() != 64 || !isHexString(expectedSha)) {
            throw new IOException("Offline bundle missing valid SHA-256 for " + name + ".");
        }

        File dest = new File(cacheDir, "bundled_" + name);
        if (dest.isFile() && (expectedSize <= 0 || dest.length() == expectedSize) && verifySha256(dest, expectedSha)) {
            emitLog(listener, "Reusing verified cached bundled " + name);
            return dest;
        }

        File part = new File(cacheDir, "bundled_" + name + ".part");
        safeDelete(part);
        try (InputStream in = am.open(BUNDLE_ASSET_DIR + "/" + name);
             FileOutputStream out = new FileOutputStream(part)) {
            copyStreamWithLimit(in, out, maxBytes);
        } catch (IOException e) {
            safeDelete(part);
            throw new IOException("Failed reading bundled asset " + name + ": " + safeMsg(e), e);
        }

        if ((expectedSize > 0 && part.length() != expectedSize) || !verifySha256(part, expectedSha)) {
            safeDelete(part);
            throw new IOException("Bundled asset checksum verification failed for " + name + ".");
        }
        if (dest.exists()) {
            safeDelete(dest);
        }
        if (!part.renameTo(dest)) {
            safeDelete(part);
            throw new IOException("Could not finalize cached bundled asset " + name + ".");
        }
        emitLog(listener, "Verified bundled " + name + " (" + dest.length() + " bytes).");
        return dest;
    }

    private File downloadAndVerify(
            ReleaseAsset asset,
            String expectedSha,
            File dest,
            long maxBytes,
            String label,
            ProgressListener listener,
            int pctStart,
            int pctEnd) throws IOException, CancelledException {
        if (dest.isFile() && (asset.size <= 0 || dest.length() == asset.size) && verifySha256(dest, expectedSha)) {
            emitLog(listener, "Reusing verified cached " + asset.name);
            return dest;
        }

        emitStep(listener, 2, "Fetching TV Artifacts", "Downloading " + asset.name + "...", pctStart);
        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        safeDelete(part);

        HttpURLConnection conn = null;
        try {
            conn = openHttpsWithRedirects(asset.url, "*/*", 6_000, 15_000);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code + " downloading " + asset.name);
            }
            long total = conn.getContentLengthLong();
            if (total <= 0) total = asset.size;
            if (total > maxBytes) {
                throw new IOException(asset.name + " exceeds maximum allowed size.");
            }
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[16 * 1024];
                long written = 0;
                int lastPct = pctStart;
                int n;
                while ((n = in.read(buf)) != -1) {
                    checkCancelled();
                    written += n;
                    if (written > maxBytes) {
                        throw new IOException(asset.name + " exceeded maximum allowed download size.");
                    }
                    out.write(buf, 0, n);
                    if (total > 0) {
                        int p = pctStart + (int) (((pctEnd - pctStart) * written) / total);
                        if (p > lastPct) {
                            lastPct = p;
                            emitStep(listener, 2, "Fetching TV Artifacts",
                                    "Downloading " + label + " (" + (written / 1024) + " KB)...", p);
                        }
                    }
                }
                out.flush();
            }
        } catch (CancelledException e) {
            safeDelete(part);
            throw e;
        } catch (IOException e) {
            safeDelete(part);
            emitLog(listener, "Failed downloading " + asset.name + ": " + safeMsg(e));
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }

        if (!verifySha256(part, expectedSha)) {
            safeDelete(part);
            emitLog(listener, "SHA-256 mismatch on downloaded " + asset.name + "; discarding.");
            return null;
        }
        if (dest.exists()) safeDelete(dest);
        if (!part.renameTo(dest)) {
            safeDelete(part);
            emitLog(listener, "Could not move verified " + asset.name + " into cache.");
            return null;
        }
        emitLog(listener, "Verified GitHub " + asset.name + " (" + dest.length() + " bytes).");
        return dest;
    }

    // ------------------------------------------------------------ deployment steps

    void deployTvd(AdbTransport adb, File tvdFile, ProgressListener listener) throws IOException {
        try {
            // Stage to .new then atomic mv to avoid ETXTBSY if an older tvd is running.
            adb.push(tvdFile, REMOTE_TVD_NEW_PATH);
            AdbTransport.ShellResult mvRes = adb.shell(
                    "chmod 755 '" + REMOTE_TVD_NEW_PATH + "' && mv -f '" + REMOTE_TVD_NEW_PATH + "' '" + REMOTE_TVD_PATH + "'");
            if (!mvRes.isOk()) {
                adb.shell("pkill -x tvd 2>/dev/null || true");
                adb.push(tvdFile, REMOTE_TVD_PATH);
                AdbTransport.ShellResult chmod = adb.shell("chmod 755 '" + REMOTE_TVD_PATH + "'");
                if (!chmod.isOk()) {
                    throw new IOException("Failed to mark tvd executable: " + chmod.combined());
                }
            }
        } catch (IOException e) {
            // Best-effort cleanup of temp file
            try {
                adb.shell("rm -f '" + REMOTE_TVD_NEW_PATH + "'");
            } catch (Exception ignored) {
            }
            throw e;
        }

        AdbTransport.ShellResult test = adb.shell("'" + REMOTE_TVD_PATH + "' --selftest");
        String out = test.combined();
        if (!test.isOk() || !out.contains("tvd ok")) {
            throw new IOException("tvd selftest failed: " + (out.isEmpty() ? "exit " + test.exitCode : out));
        }
        emitLog(listener, "tvd selftest: " + out.trim());

        // Gracefully stop older tvd so the restarted launcher brings up the new binary cleanly.
        try {
            adb.shell("pkill -x tvd 2>/dev/null || true");
        } catch (Exception ignored) {
        }
    }

    String installLauncher(AdbTransport adb, File apkFile, String fallbackVersion, ProgressListener listener)
            throws IOException {
        adb.installApk(apkFile);
        emitLog(listener, "RoxControllerTV installed cleanly.");

        // Non-fatal privileged setup helpers (default home handoff happens cleanly in Apply after snapshot).
        try {
            AdbTransport.ShellResult op = adb.shell(
                    "appops set " + TV_PKG + " SYSTEM_ALERT_WINDOW allow");
            emitLog(listener, op.isOk()
                    ? "Granted overlay permission."
                    : "Overlay permission note: " + op.combined());
        } catch (Exception e) {
            emitLog(listener, "Overlay permission skipped: " + safeMsg(e));
        }
        try {
            AdbTransport.ShellResult wss = adb.shell(
                    "pm grant " + TV_PKG + " android.permission.WRITE_SECURE_SETTINGS");
            emitLog(listener, wss.isOk()
                    ? "Granted WRITE_SECURE_SETTINGS."
                    : "WRITE_SECURE_SETTINGS note: " + wss.combined());
        } catch (Exception e) {
            emitLog(listener, "WRITE_SECURE_SETTINGS skipped: " + safeMsg(e));
        }
        try {
            AdbTransport.ShellResult ws = adb.shell(
                    "appops set " + TV_PKG + " WRITE_SETTINGS allow");
            emitLog(listener, ws.isOk()
                    ? "Granted WRITE_SETTINGS."
                    : "WRITE_SETTINGS note: " + ws.combined());
        } catch (Exception e) {
            emitLog(listener, "WRITE_SETTINGS skipped: " + safeMsg(e));
        }

        String ver = fallbackVersion;
        try {
            AdbTransport.ShellResult dump = adb.shell(
                    "dumpsys package " + TV_PKG + " | grep -m1 versionName=");
            Matcher m = VERSION_NAME_PAT.matcher(dump.output);
            if (m.find()) {
                ver = m.group(1).trim();
            }
        } catch (Exception ignored) {
        }
        return safe(ver);
    }

    void amStartLauncher(AdbTransport adb, ProgressListener listener) {
        try {
            AdbTransport.ShellResult r = adb.shell(
                    "am force-stop " + TV_PKG
                            + " && am start -a android.intent.action.MAIN -c android.intent.category.HOME -n "
                            + TV_HOME_ACTIVITY);
            if (!r.isOk()) {
                AdbTransport.ShellResult fb = adb.shell(
                        "am start -a android.intent.action.MAIN -c android.intent.category.HOME -p " + TV_PKG);
                emitLog(listener, fb.isOk() ? "Launcher started via package intent." : "Launcher start note: " + fb.combined());
            } else {
                emitLog(listener, "Launcher started.");
            }
        } catch (Exception e) {
            emitLog(listener, "Launcher start warning: " + safeMsg(e));
        }
    }

    private boolean checkTvdRunning(AdbTransport adb) {
        try {
            AdbTransport.ShellResult r = adb.shell("ps -A | grep '[t]vd' || ps | grep '[t]vd' || true");
            String out = r.output;
            if (out == null || out.trim().isEmpty()) return false;
            for (String line : out.split("\\r?\\n")) {
                String t = line.trim();
                if (t.endsWith(" tvd") || t.endsWith("/tvd") || t.contains("/data/local/tmp/tvd")) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean checkLauncherHttp(String host, int port) {
        if (probeHttp("http://" + host + ":" + port + "/api/pair/status?id=__probe__")) {
            return true;
        }
        return probeHttp("http://" + host + ":" + port + "/api/health");
    }

    private boolean probeHttp(String urlStr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1_500);
            conn.setReadTimeout(2_000);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) {
                try (InputStream in = conn.getInputStream()) {
                    String body = readUtf8Limited(in, 4096);
                    if (urlStr.contains("/api/pair/status")) {
                        return body.contains("No pairing request") || body.trim().startsWith("{");
                    }
                    return true;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return false;
    }

    // ------------------------------------------------------------ TV inspection helpers

    private TvSnapshot readHardwareAndSettings(AdbTransport adb, ProgressListener listener) {
        String abi = safeShell(adb, "getprop ro.product.cpu.abi");
        if (abi.isEmpty()) {
            String abilist = safeShell(adb, "getprop ro.product.cpu.abilist");
            if (!abilist.isEmpty()) {
                abi = abilist.split(",")[0].trim();
            }
        }
        String model = safeShell(adb, "getprop ro.product.model");
        String manufacturer = safeShell(adb, "getprop ro.product.manufacturer");
        int sdkInt = parsePositiveInt(safeShell(adb, "getprop ro.build.version.sdk"));
        String release = safeShell(adb, "getprop ro.build.version.release");

        String meminfo = safeShell(adb, "cat /proc/meminfo");
        int ramTotalMb = parseMeminfoMb(meminfo, "MemTotal:");
        int ramAvailMb = parseMeminfoMb(meminfo, "MemAvailable:");
        if (ramAvailMb <= 0) {
            ramAvailMb = parseMeminfoMb(meminfo, "MemFree:") + parseMeminfoMb(meminfo, "Cached:");
        }

        String dfOut = safeShell(adb, "df -k /data 2>/dev/null || df /data 2>/dev/null");
        int storageFreeMb = parseStorageFreeMb(dfOut);

        String animW = cleanSetting(safeShell(adb, "settings get global window_animation_scale"));
        String animT = cleanSetting(safeShell(adb, "settings get global transition_animation_scale"));
        String animA = cleanSetting(safeShell(adb, "settings get global animator_duration_scale"));
        String dnsMode = cleanSetting(safeShell(adb, "settings get global private_dns_mode"));
        String dnsSpec = cleanSetting(safeShell(adb, "settings get global private_dns_specifier"));
        String homePkg = parseHomePackage(safeShell(adb,
                "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null"
                        + " || pm resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null"));

        return new TvSnapshot(
                model, manufacturer, abi, sdkInt, release,
                ramTotalMb, ramAvailMb, storageFreeMb,
                Collections.emptyList(), Collections.emptyList(),
                animW, animT, animA, dnsMode, dnsSpec, homePkg);
    }

    static final int MIN_OPTIONAL_HEADROOM_MB = 150;
    static final int EST_MROWSER_INSTALL_MB = 15;
    static final int EST_KODI_INSTALL_MB = 100;
    static final String BADGE_HASH_VERIFIED = "SHA-256 verified";
    static final String BADGE_HASH_UNVERIFIED = "Official HTTPS · unverified hash";

    static final class ClassifiedPackages {
        final Set<String> enabledUser;
        final Set<String> disabledUser;
        final Set<String> enabledSys;
        final Set<String> disabledSys;

        ClassifiedPackages(Set<String> enabledUser, Set<String> disabledUser,
                           Set<String> enabledSys, Set<String> disabledSys) {
            this.enabledUser = enabledUser;
            this.disabledUser = disabledUser;
            this.enabledSys = enabledSys;
            this.disabledSys = disabledSys;
        }
    }

    /**
     * Pure-Java package classification seam. When an older ROM doesn't combine {@code -d} with
     * {@code -3}/{@code -s}, cross-checks {@code pm list packages -d} against {@code -3} and
     * {@code -s} so disabled user apps are never misclassified as system apps.
     */
    static ClassifiedPackages classifyPackages(String enabledUserOut, String enabledSysOut,
                                               String disabledUserOut, String disabledSysOut,
                                               String allDisabledOut,
                                               String allUserOut, String allSysOut) {
        Set<String> enabledUser = parsePackageList(enabledUserOut);
        Set<String> enabledSys = parsePackageList(enabledSysOut);
        Set<String> disabledUser = parsePackageList(disabledUserOut);
        Set<String> disabledSys = parsePackageList(disabledSysOut);

        if (disabledUser.isEmpty() && disabledSys.isEmpty()) {
            Set<String> allDisabled = parsePackageList(allDisabledOut);
            Set<String> allUser = parsePackageList(allUserOut);
            Set<String> allSys = parsePackageList(allSysOut);
            for (String p : allDisabled) {
                if (allUser.contains(p)) {
                    disabledUser.add(p);
                    enabledUser.remove(p);
                } else if (allSys.contains(p)) {
                    disabledSys.add(p);
                    enabledSys.remove(p);
                } else {
                    disabledSys.add(p);
                    enabledSys.remove(p);
                }
            }
        }
        return new ClassifiedPackages(enabledUser, disabledUser, enabledSys, disabledSys);
    }

    private List<AppEntry> listInstalledApps(AdbTransport adb, ProgressListener listener) {
        String e3 = safeShell(adb, "pm list packages -e -3");
        String es = safeShell(adb, "pm list packages -e -s");
        String d3 = safeShell(adb, "pm list packages -d -3");
        String ds = safeShell(adb, "pm list packages -d -s");
        String allDisabled = "";
        String allUser = "";
        String allSys = "";

        // Fallback if older ROM doesn't combine -d with -3/-s cleanly.
        if (parsePackageList(d3).isEmpty() && parsePackageList(ds).isEmpty()) {
            allDisabled = safeShell(adb, "pm list packages -d");
            if (!parsePackageList(allDisabled).isEmpty()) {
                allUser = safeShell(adb, "pm list packages -3");
                allSys = safeShell(adb, "pm list packages -s");
            }
        }

        ClassifiedPackages cls = classifyPackages(e3, es, d3, ds, allDisabled, allUser, allSys);

        Map<String, AppEntry> byPkg = new LinkedHashMap<>();
        addEntries(byPkg, cls.enabledUser, false, true);
        addEntries(byPkg, cls.disabledUser, false, false);
        addEntries(byPkg, cls.enabledSys, true, true);
        addEntries(byPkg, cls.disabledSys, true, false);

        List<AppEntry> list = new ArrayList<>(byPkg.values());
        list.sort(Comparator
                .comparing((AppEntry a) -> a.isSystem)
                .thenComparing(a -> !a.isEnabled)
                .thenComparing(a -> a.label.toLowerCase(Locale.US)));
        emitLog(listener, "Inspected " + list.size() + " TV packages ("
                + (cls.enabledUser.size() + cls.disabledUser.size()) + " user apps).");
        return list;
    }

    private void addEntries(Map<String, AppEntry> out, Set<String> pkgs, boolean isSystem, boolean isEnabled) {
        for (String pkg : pkgs) {
            if (!out.containsKey(pkg)) {
                out.put(pkg, new AppEntry(pkg, resolveLabel(pkg), isSystem, isEnabled));
            }
        }
    }

    private List<String> listHdmiInputs(AdbTransport adb, ProgressListener listener) {
        String out = safeShell(adb, "dumpsys tv_input 2>/dev/null");
        List<String> inputs = parseHdmiInputs(out);
        if (inputs.isEmpty()) {
            String query = safeShell(adb,
                    "content query --uri content://android.media.tv/channel --projection display_name 2>/dev/null | head -n 40");
            inputs = parseHdmiInputs(query);
        }
        emitLog(listener, "Detected " + inputs.size() + " HDMI input(s).");
        return inputs;
    }

    // ------------------------------------------------------------ pure parsing helpers (unit-testable)

    static final class HomeState {
        final String resolvedComponent;
        final List<String> homeComponents;
        final List<String> competingPackages;
        final boolean inventoryComplete;

        HomeState(String resolvedComponent, List<String> homeComponents, List<String> competingPackages) {
            this(resolvedComponent, homeComponents, competingPackages, true);
        }

        HomeState(String resolvedComponent, List<String> homeComponents, List<String> competingPackages,
                  boolean inventoryComplete) {
            this.resolvedComponent = safe(resolvedComponent);
            this.homeComponents = Collections.unmodifiableList(new ArrayList<>(homeComponents));
            this.competingPackages = Collections.unmodifiableList(new ArrayList<>(competingPackages));
            this.inventoryComplete = inventoryComplete;
        }

        boolean hasRoxHome() {
            for (String comp : homeComponents) {
                if (comp.startsWith(TV_PKG + "/")) return true;
            }
            return false;
        }

        boolean isValidForDisable() {
            if (!inventoryComplete || homeComponents.isEmpty() || resolvedComponent.isEmpty()) {
                return false;
            }
            if (TvPersonalizePlan.packageFromComponent(resolvedComponent).isEmpty()) {
                return false;
            }
            for (String comp : homeComponents) {
                if (TvPersonalizePlan.packageFromComponent(comp).isEmpty()) {
                    return false;
                }
            }
            for (String cp : competingPackages) {
                if (!TvPersonalizePlan.isValidPackageName(cp)) {
                    return false;
                }
            }
            return true;
        }
    }

    static final class HomeQueryResult {
        final List<String> components;
        final boolean valid;
        final boolean sawPartialOrCorrupt;

        HomeQueryResult(List<String> components, boolean valid, boolean sawPartialOrCorrupt) {
            this.components = Collections.unmodifiableList(new ArrayList<>(components));
            this.valid = valid;
            this.sawPartialOrCorrupt = sawPartialOrCorrupt;
        }
    }

    static final class HomeComponentResult {
        final String component;
        final boolean valid;
        final boolean sawPartialOrCorrupt;

        HomeComponentResult(String component, boolean valid, boolean sawPartialOrCorrupt) {
            this.component = safe(component);
            this.valid = valid;
            this.sawPartialOrCorrupt = sawPartialOrCorrupt;
        }
    }

    static final class DefaultHomeResult {
        final boolean ok;
        final String resolvedComponent;
        final String message;

        DefaultHomeResult(boolean ok, String resolvedComponent, String message) {
            this.ok = ok;
            this.resolvedComponent = safe(resolvedComponent);
            this.message = safe(message);
        }
    }

    static final String CMD_RESOLVE_HOME_PRIMARY =
            "cmd package resolve-activity --brief --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME";
    static final String CMD_RESOLVE_HOME_PM_FALLBACK =
            "pm resolve-activity --brief --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME";
    static final String CMD_QUERY_HOME_PRIMARY =
            "cmd package query-activities --brief --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME";
    static final String CMD_QUERY_HOME_INTENT_FALLBACK =
            "cmd package query-intent-activities --brief --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME";
    static final String CMD_QUERY_HOME_PM_FALLBACK =
            "pm query-activities --brief --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME";

    static final int MAX_HOME_OUTPUT_BYTES = 64 * 1024;

    private static final String EXPECTED_HOME_SUBCOMMANDS =
            "(?:resolve-activity|query-activities|query-intent-activities)";

    private static final Pattern HOME_CMD_UNAVAILABLE_LINE = Pattern.compile(
            "^(?:"
                    + "(?:error:\\s*)?unknown command(?::\\s*(?:'"
                    + EXPECTED_HOME_SUBCOMMANDS + "'|" + EXPECTED_HOME_SUBCOMMANDS
                    + ")|\\s+'" + EXPECTED_HOME_SUBCOMMANDS + "')\\.?"
                    + "|(?:error:\\s*)?no shell command implementation\\.?"
                    + "|(?:error:\\s*)?can't find service:\\s*package\\.?"
                    + "|(?:(?:/system/bin/)?sh:\\s*(?:<[^>]+>(?:\\[\\d+\\])?:\\s*)?(?:\\d+:\\s*)?)?(?:cmd|pm):\\s*(?:inaccessible or )?not found\\.?"
                    + "|cmd:\\s*can't find service:\\s*package\\.?"
                    + ")$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern HOME_COUNT_LINE =
            Pattern.compile("^(\\d+)\\s+activit(?:y|ies)\\s+found:?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern HOME_ACTIVITY_HEADER =
            Pattern.compile("^Activity\\s+#\\d+:$", Pattern.CASE_INSENSITIVE);
    private static final Pattern HOME_PRIORITY_LINE =
            Pattern.compile("^priority=-?\\d+(?:\\s+[A-Za-z][A-Za-z0-9_]*=[A-Za-z0-9_.:\\-]+)*$");
    private static final Pattern HOME_NAME_LINE =
            Pattern.compile("^name=[A-Za-z0-9_.$:/\\-]+$");

    static boolean exceedsHomeOutputByteLimit(String text) {
        if (text == null) return true;
        if (text.length() > MAX_HOME_OUTPUT_BYTES) return true;
        return text.getBytes(StandardCharsets.UTF_8).length > MAX_HOME_OUTPUT_BYTES;
    }

    private static boolean exceedsCombinedHomeOutputByteLimit(String out, String err) {
        if (out == null || err == null) return true;
        if (out.length() > MAX_HOME_OUTPUT_BYTES || err.length() > MAX_HOME_OUTPUT_BYTES) return true;
        int outBytes = out.getBytes(StandardCharsets.UTF_8).length;
        if (outBytes > MAX_HOME_OUTPUT_BYTES) return true;
        int errBytes = err.getBytes(StandardCharsets.UTF_8).length;
        return errBytes > MAX_HOME_OUTPUT_BYTES - outBytes;
    }

    static boolean isConfirmedCommandUnavailable(String out, String err) {
        if (out == null || err == null) return false;
        if (exceedsCombinedHomeOutputByteLimit(out, err)) return false;
        boolean sawUnavailableLine = false;
        for (String part : new String[]{out, err}) {
            for (String raw : part.split("\\r?\\n", -1)) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                if (!HOME_CMD_UNAVAILABLE_LINE.matcher(line).matches()) {
                    return false;
                }
                sawUnavailableLine = true;
            }
        }
        return sawUnavailableLine;
    }

    static List<String> queryHomeActivitiesWithFallback(java.util.function.Function<String, String> runner) {
        HomeQueryResult res = queryHomeActivitiesStrictWithFallback(runner);
        return res.valid ? res.components : Collections.emptyList();
    }

    static HomeQueryResult queryHomeActivitiesStrictWithFallback(java.util.function.Function<String, String> runner) {
        if (runner == null) return new HomeQueryResult(Collections.emptyList(), false, true);
        return queryHomeActivitiesFromShell(cmd -> {
            String out = runner.apply(cmd);
            if (out == null) return null;
            return new AdbTransport.ShellResult(0, out, "");
        });
    }

    static HomeQueryResult queryHomeActivitiesFromShell(
            java.util.function.Function<String, AdbTransport.ShellResult> runner) {
        if (runner == null) return new HomeQueryResult(Collections.emptyList(), false, true);
        String[] cmds = {
                CMD_QUERY_HOME_PRIMARY,
                CMD_QUERY_HOME_INTENT_FALLBACK,
                CMD_QUERY_HOME_PM_FALLBACK
        };
        for (String cmd : cmds) {
            AdbTransport.ShellResult r = runner.apply(cmd);
            if (r == null) {
                // Null signals transport failure -> fail closed immediately.
                return new HomeQueryResult(Collections.emptyList(), false, true);
            }
            String out = r.output == null ? "" : r.output;
            String err = r.error == null ? "" : r.error;
            if (exceedsCombinedHomeOutputByteLimit(out, err)) {
                // Truncated/oversized UTF-8 output -> fail closed immediately.
                return new HomeQueryResult(Collections.emptyList(), false, true);
            }
            if (!r.isOk()) {
                // Inspect stdout/stderr on non-zero exits; only confirmed unavailability allows fallback.
                if (isConfirmedCommandUnavailable(out, err)) {
                    continue;
                }
                return new HomeQueryResult(Collections.emptyList(), false, true);
            }
            if (!err.trim().isEmpty()) {
                if (out.trim().isEmpty() && isConfirmedCommandUnavailable(err, "")) {
                    continue;
                }
                return new HomeQueryResult(Collections.emptyList(), false, true);
            }
            if (isConfirmedCommandUnavailable(out, "")) {
                continue;
            }
            HomeQueryResult parsed = parseHomeActivitiesStrict(out);
            if (parsed.valid) {
                return parsed;
            }
            // Empty, partial, or malformed output must never fall back to a secondary command.
            return new HomeQueryResult(Collections.emptyList(), false, true);
        }
        return new HomeQueryResult(Collections.emptyList(), false, false);
    }

    static HomeComponentResult resolveHomeComponentStrictWithFallback(java.util.function.Function<String, String> runner) {
        if (runner == null) return new HomeComponentResult("", false, true);
        return resolveHomeComponentFromShell(cmd -> {
            String out = runner.apply(cmd);
            if (out == null) return null;
            return new AdbTransport.ShellResult(0, out, "");
        });
    }

    static HomeComponentResult resolveHomeComponentFromShell(
            java.util.function.Function<String, AdbTransport.ShellResult> runner) {
        if (runner == null) return new HomeComponentResult("", false, true);
        String[] cmds = {
                CMD_RESOLVE_HOME_PRIMARY,
                CMD_RESOLVE_HOME_PM_FALLBACK
        };
        for (String cmd : cmds) {
            AdbTransport.ShellResult r = runner.apply(cmd);
            if (r == null) {
                return new HomeComponentResult("", false, true);
            }
            String out = r.output == null ? "" : r.output;
            String err = r.error == null ? "" : r.error;
            if (exceedsCombinedHomeOutputByteLimit(out, err)) {
                return new HomeComponentResult("", false, true);
            }
            if (!r.isOk()) {
                if (isConfirmedCommandUnavailable(out, err)) {
                    continue;
                }
                return new HomeComponentResult("", false, true);
            }
            if (!err.trim().isEmpty()) {
                if (out.trim().isEmpty() && isConfirmedCommandUnavailable(err, "")) {
                    continue;
                }
                return new HomeComponentResult("", false, true);
            }
            if (isConfirmedCommandUnavailable(out, "")) {
                continue;
            }
            HomeComponentResult parsed = parseHomeComponentStrict(out);
            if (parsed.valid) {
                return parsed;
            }
            return new HomeComponentResult("", false, true);
        }
        return new HomeComponentResult("", false, false);
    }

    /**
     * Fail-closed guard before any {@code pm disable-user}: requires a valid non-protected
     * package and a verified, complete HOME inventory (including resolved component) with zero matches.
     */
    static boolean mayDisable(String pkg, HomeState homes, TvProfile profile) {
        if (pkg == null) return false;
        String p = pkg.trim();
        if (!TvPersonalizePlan.isValidPackageName(p)) return false;
        if (TvPersonalizePlan.isProtectedPackage(p, profile)) return false;
        if (homes == null || !homes.isValidForDisable()) {
            return false;
        }
        String resolvedPkg = TvPersonalizePlan.packageFromComponent(homes.resolvedComponent);
        if (resolvedPkg.isEmpty() || p.equals(resolvedPkg)) return false;
        for (String comp : homes.homeComponents) {
            String cp = TvPersonalizePlan.packageFromComponent(comp);
            if (cp.isEmpty()) return false; // malformed/incomplete inventory -> fail closed
            if (p.equals(cp)) return false;
        }
        for (String cp : homes.competingPackages) {
            if (p.equals(cp)) return false;
        }
        return true;
    }

    HomeState readHomeState(AdbTransport adb) {
        HomeComponentResult resolved = resolveHomeComponentFromShell(cmd -> strictHomeShellResult(adb, cmd));
        HomeQueryResult queried = queryHomeActivitiesFromShell(cmd -> strictHomeShellResult(adb, cmd));
        boolean complete = resolved.valid && queried.valid;
        List<String> components = queried.valid ? queried.components : Collections.emptyList();
        List<String> competing = new ArrayList<>();
        if (queried.valid) {
            Set<String> enabledPkgs = parsePackageList(safeShell(adb, "pm list packages -e"));
            for (String comp : components) {
                String pkg = TvPersonalizePlan.packageFromComponent(comp);
                if (pkg.isEmpty() || !TvPersonalizePlan.isRestorableHomePackage(pkg)) continue;
                if (!enabledPkgs.isEmpty() && !enabledPkgs.contains(pkg)) continue;
                if (!competing.contains(pkg)) competing.add(pkg);
            }
        }
        return new HomeState(resolved.valid ? resolved.component : "", components, competing, complete);
    }

    private static AdbTransport.ShellResult strictHomeShellResult(AdbTransport adb, String cmd) {
        try {
            return adb.shell(cmd);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Non-destructive default launcher request:
     * - Preflight verifies com.rox.controller.tv/.HomeActivity is present in HOME query results.
     * - Runs set-home-activity (with --user 0, fallback without) and verifies resolve-activity.
     * - Never disables any stock or competing launcher.
     */
    DefaultHomeResult activateDefaultHome(AdbTransport adb, ProgressListener listener) {
        HomeState before = readHomeState(adb);
        if (!before.hasRoxHome()) {
            String msg = "Guardrail: Rox TV Launcher HOME activity was not found; left existing launchers untouched.";
            emitLog(listener, msg);
            return new DefaultHomeResult(false, before.resolvedComponent, msg);
        }

        runSetHomeActivity(adb, TV_HOME_ACTIVITY, listener);
        String after = readResolvedHomeComponent(adb);
        if (after.startsWith(TV_PKG + "/")) {
            emitLog(listener, "Default HOME verified: " + after);
            return new DefaultHomeResult(true, after, "Rox Launcher set as default home.");
        }

        String msg = "TV kept " + after + " as default home. Select Rox in Default apps → Home (other launchers stay enabled).";
        emitLog(listener, msg);
        return new DefaultHomeResult(false, after, msg);
    }

    private String readResolvedHomeComponent(AdbTransport adb) {
        return parseHomeComponent(safeShell(adb,
                "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null"
                        + " || pm resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null"));
    }

    private void runSetHomeActivity(AdbTransport adb, String component, ProgressListener listener) {
        if (!TvPersonalizePlan.isValidComponentName(component)) return;
        try {
            AdbTransport.ShellResult r = adb.shell("cmd package set-home-activity --user 0 " + component);
            if (!r.isOk()) {
                AdbTransport.ShellResult fb = adb.shell("cmd package set-home-activity " + component);
                emitLog(listener, fb.isOk()
                        ? "set-home-activity applied (fallback): " + component
                        : "set-home-activity note: " + fb.combined());
            } else {
                emitLog(listener, "set-home-activity applied: " + component);
            }
        } catch (Exception e) {
            emitLog(listener, "set-home-activity skipped: " + safeMsg(e));
        }
    }

    static boolean isX86Abi(String abi) {
        if (abi == null) return false;
        String clean = abi.trim().toLowerCase(Locale.US);
        return "x86_64".equals(clean) || "x86".equals(clean) || "i686".equals(clean);
    }

    static String resolveTvdBinaryName(String abi) {
        if (abi == null) return null;
        String clean = abi.trim().toLowerCase(Locale.US);
        if ("arm64-v8a".equals(clean)) return "tvd-aarch64";
        if ("armeabi-v7a".equals(clean) || "armeabi".equals(clean)) return "tvd-armv7";
        return null;
    }

    static Map<String, String> parseChecksumsFromText(String text) {
        Map<String, String> map = new HashMap<>();
        if (text == null || text.isEmpty()) return map;
        for (String rawLine : text.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;

            // 1) Standard SHA256SUMS line: "<hex>  filename" or "<hex> *filename"
            Matcher sha = SHA_LINE.matcher(line);
            if (sha.matches()) {
                String hash = sha.group(1).toLowerCase(Locale.US);
                String name = baseName(sha.group(2));
                if (!name.isEmpty()) {
                    map.put(name.toLowerCase(Locale.US), hash);
                }
                continue;
            }

            // 2) Markdown release note table or "filename: <hex>" line
            Matcher hex = HEX64.matcher(line);
            if (!hex.find()) continue;
            String hash = hex.group(1).toLowerCase(Locale.US);
            String remainder = line.replace(hex.group(1), " ").replace('|', ' ').replace('`', ' ');
            for (String token : remainder.split("[\\s:,;()\\[\\]]+")) {
                String clean = baseName(token.trim());
                if (clean.isEmpty()) continue;
                String lower = clean.toLowerCase(Locale.US);
                if (lower.endsWith(".apk") || lower.startsWith("tvd-")) {
                    map.put(lower, hash);
                    break;
                }
            }
        }
        return map;
    }

    private static String lookupChecksum(Map<String, String> map, String fileName) {
        if (map == null || fileName == null) return null;
        return map.get(fileName.toLowerCase(Locale.US));
    }

    static Set<String> parsePackageList(String output) {
        Set<String> pkgs = new LinkedHashSet<>();
        if (output == null || output.isEmpty()) return pkgs;
        for (String raw : output.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("package:")) {
                String p = line.substring("package:".length()).trim();
                if (!p.isEmpty()) pkgs.add(p);
            }
        }
        return pkgs;
    }

    static int parseMeminfoMb(String meminfo, String key) {
        if (meminfo == null || key == null) return 0;
        for (String raw : meminfo.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith(key)) {
                String rest = line.substring(key.length()).trim();
                String[] parts = rest.split("\\s+");
                if (parts.length > 0) {
                    long kb = parsePositiveLong(parts[0]);
                    return (int) (kb / 1024L);
                }
            }
        }
        return 0;
    }

    static int parseStorageFreeMb(String dfOut) {
        if (dfOut == null || dfOut.isEmpty()) return 0;
        String[] lines = dfOut.trim().split("\\r?\\n");
        for (int i = lines.length - 1; i >= 1; i--) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            String[] cols = line.split("\\s+");
            if (cols.length >= 4) {
                long kb = parseSizeTokenToKb(cols[3]);
                if (kb > 0) return (int) (kb / 1024L);
            }
        }
        return 0;
    }

    private static long parseSizeTokenToKb(String tok) {
        if (tok == null || tok.isEmpty()) return 0;
        String t = tok.trim().toUpperCase(Locale.US);
        try {
            if (t.endsWith("G")) return (long) (Double.parseDouble(t.substring(0, t.length() - 1)) * 1024 * 1024);
            if (t.endsWith("M")) return (long) (Double.parseDouble(t.substring(0, t.length() - 1)) * 1024);
            if (t.endsWith("K")) return (long) Double.parseDouble(t.substring(0, t.length() - 1));
            return Long.parseLong(t);
        } catch (Exception e) {
            return 0;
        }
    }

    static HomeComponentResult parseHomeComponentStrict(String output) {
        if (output == null || exceedsHomeOutputByteLimit(output)) return new HomeComponentResult("", false, true);
        if (output.trim().isEmpty()) return new HomeComponentResult("", false, false);
        List<String> found = new ArrayList<>();
        boolean sawUnparseable = false;
        for (String raw : output.split("\\r?\\n", -1)) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (HOME_PRIORITY_LINE.matcher(line).matches()
                    || HOME_NAME_LINE.matcher(line).matches()) {
                continue;
            }
            if (TvPersonalizePlan.isValidComponentName(line)) {
                found.add(line);
                continue;
            }
            sawUnparseable = true;
        }
        boolean valid = !sawUnparseable && found.size() == 1;
        boolean sawPartialOrCorrupt = !valid && !output.trim().isEmpty();
        return new HomeComponentResult(valid ? found.get(0) : "", valid, sawPartialOrCorrupt);
    }

    static String parseHomeComponent(String output) {
        HomeComponentResult res = parseHomeComponentStrict(output);
        return res.valid ? res.component : "";
    }

    static HomeQueryResult parseHomeActivitiesStrict(String output) {
        if (output == null || exceedsHomeOutputByteLimit(output)) {
            return new HomeQueryResult(Collections.emptyList(), false, true);
        }
        if (output.trim().isEmpty()) return new HomeQueryResult(Collections.emptyList(), false, false);
        List<String> out = new ArrayList<>();
        Integer declaredCount = null;
        int rawComponentCount = 0;
        boolean expectComponent = false;
        boolean sawUnparseable = false;
        for (String raw : output.split("\\r?\\n", -1)) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            Matcher countMatcher = HOME_COUNT_LINE.matcher(line);
            if (countMatcher.matches()) {
                if (expectComponent) {
                    sawUnparseable = true;
                    continue;
                }
                try {
                    int count = Integer.parseInt(countMatcher.group(1));
                    if (declaredCount != null && declaredCount != count) {
                        sawUnparseable = true;
                    } else {
                        declaredCount = count;
                    }
                } catch (NumberFormatException e) {
                    sawUnparseable = true;
                }
                continue;
            }
            if (HOME_ACTIVITY_HEADER.matcher(line).matches()) {
                if (expectComponent) {
                    sawUnparseable = true;
                }
                expectComponent = true;
                continue;
            }
            if (HOME_PRIORITY_LINE.matcher(line).matches()
                    || HOME_NAME_LINE.matcher(line).matches()) {
                continue;
            }
            if (TvPersonalizePlan.isValidComponentName(line)) {
                rawComponentCount++;
                expectComponent = false;
                if (!out.contains(line)) {
                    out.add(line);
                }
                continue;
            }
            sawUnparseable = true;
        }
        boolean countMatches = declaredCount == null || declaredCount == rawComponentCount;
        boolean valid = !sawUnparseable && !expectComponent && !out.isEmpty() && countMatches;
        boolean sawPartialOrCorrupt = !valid && !output.trim().isEmpty();
        return new HomeQueryResult(valid ? out : Collections.emptyList(), valid, sawPartialOrCorrupt);
    }

    static List<String> parseHomeActivities(String output) {
        HomeQueryResult res = parseHomeActivitiesStrict(output);
        return res.valid ? res.components : Collections.emptyList();
    }

    static String parseHomePackage(String output) {
        String comp = parseHomeComponent(output);
        return comp.isEmpty() ? "" : TvPersonalizePlan.packageFromComponent(comp);
    }

    static List<String> parseHdmiInputs(String output) {
        TreeSet<String> found = new TreeSet<>();
        if (output == null || output.isEmpty()) return Collections.emptyList();
        for (String raw : output.split("\\r?\\n")) {
            String line = raw.trim();
            String upper = line.toUpperCase(Locale.US);
            if (!upper.contains("HDMI")) continue;
            Matcher m = HDMI_PORT_PAT.matcher(line);
            if (m.find()) {
                String num = m.group(1) != null ? m.group(1) : m.group(2);
                if (num != null) {
                    int n = parsePositiveInt(num);
                    if (n >= 1 && n <= 8) {
                        found.add("HDMI " + n);
                    }
                }
            } else if (upper.contains("TYPE_HDMI")) {
                found.add("HDMI");
            }
        }
        return new ArrayList<>(found);
    }

    static String resolveLabel(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        String known = KNOWN_APP_LABELS.get(pkg);
        if (known != null) return known;
        String[] parts = pkg.split("\\.");
        for (int i = parts.length - 1; i >= 0; i--) {
            String p = parts[i].trim();
            if (p.isEmpty()) continue;
            String lower = p.toLowerCase(Locale.US);
            if (i > 0 && (lower.equals("tv") || lower.equals("atv") || lower.equals("android") || lower.equals("app")
                    || lower.equals("leanback") || lower.equals("prod") || lower.equals("release")
                    || lower.equals("pro") || lower.equals("one") || lower.equals("lite")
                    || lower.equals("live") || lower.equals("mobile"))) {
                continue;
            }
            return humanizeToken(p);
        }
        return pkg;
    }

    private static String humanizeToken(String token) {
        String spaced = token.replace('_', ' ').replace('-', ' ').trim();
        StringBuilder sb = new StringBuilder();
        for (String w : spaced.split("\\s+")) {
            if (w.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(w.charAt(0)));
            if (w.length() > 1) sb.append(w.substring(1));
        }
        return sb.toString();
    }

    private static Map<String, String> buildKnownLabels() {
        Map<String, String> m = new HashMap<>();
        m.put("com.rox.controller.tv", "Rox Controller TV");
        m.put("com.google.android.youtube.tv", "YouTube");
        m.put("com.teamsmart.videomanager.tv", "SmartTube");
        m.put("com.liskovsoft.smarttubetv.beta", "SmartTube Beta");
        m.put("com.liskovsoft.smarttubetv", "SmartTube");
        m.put("com.netflix.ninja", "Netflix");
        m.put("com.amazon.amazonvideo.livingroom", "Prime Video");
        m.put("com.amazon.avod.thirdpartyclient", "Prime Video");
        m.put("in.startv.hotstar", "JioHotstar");
        m.put("com.disney.disneyplus", "Disney+");
        m.put("com.jio.media.ondemand", "JioCinema");
        m.put("com.sonyliv", "SonyLIV");
        m.put("com.graymatrix.did", "ZEE5");
        m.put("com.mxtech.videoplayer.ad", "MX Player");
        m.put("com.mxtech.videoplayer.pro", "MX Player Pro");
        m.put("com.apple.atve.androidtv.appletv", "Apple TV");
        m.put("com.hbo.hbonow", "Max");
        m.put("com.wbd.stream", "Max");
        m.put("com.hulu.livingroomplus", "Hulu");
        m.put("com.peacocktv.peacockandroid", "Peacock");
        m.put("com.cbs.ott", "Paramount+");
        m.put("com.tubitv", "Tubi");
        m.put("tv.pluto.android", "Pluto TV");
        m.put("tv.twitch.android.app", "Twitch");
        m.put("com.spotify.tv.android", "Spotify");
        m.put("com.vzy.one.atv", "VZY");
        m.put("com.fastway.fastwaylivetv", "Fastway Live TV");
        m.put("com.nk.live_tv", "Live TV");
        m.put("ca.dstudio.atvlauncher.pro", "ATV Launcher Pro");
        m.put("com.google.android.youtube.tvmusic", "YouTube Music");
        m.put("org.xbmc.kodi", "Kodi");
        m.put("com.plexapp.android", "Plex");
        m.put("org.videolan.vlc", "VLC");
        m.put("org.courville.nova", "Nova Video Player");
        m.put("com.stremio.one", "Stremio");
        m.put("com.esaba.downloader", "Downloader");
        m.put("com.phlox.tvwebbrowser", "TV Bro");
        m.put("net.mrowser", "mrowser");
        m.put("com.lonelycatgames.Xplore", "X-plore");
        m.put("com.cxinventor.file.explorer", "Cx File Explorer");
        m.put("com.android.vending", "Play Store");
        m.put("com.android.tv.settings", "TV Settings");
        m.put("com.google.android.tvlauncher", "Android TV Home");
        m.put("com.google.android.apps.tv.launcherx", "Google TV Home");
        m.put("com.google.android.katniss", "Google Assistant");
        m.put("com.google.android.apps.mediashell", "Chromecast built-in");
        return Collections.unmodifiableMap(m);
    }

    // ------------------------------------------------------------ optional apps (mrowser & Kodi)

    static final class OptionalInstallOutcome {
        final List<String> newlyInstalledPackages;
        final List<String> warnings;
        final String prevDefaultBrowser;
        final boolean mrowserReady;
        final boolean kodiReady;
        final boolean defaultBrowserUpdated;
        final boolean mrowserHashVerified;
        final boolean kodiHashVerified;
        final String mrowserHashBadge;
        final String kodiHashBadge;

        OptionalInstallOutcome(List<String> newlyInstalledPackages, List<String> warnings,
                               String prevDefaultBrowser, boolean mrowserReady,
                               boolean kodiReady, boolean defaultBrowserUpdated) {
            this(newlyInstalledPackages, warnings, prevDefaultBrowser, mrowserReady, kodiReady,
                    defaultBrowserUpdated, false, false, BADGE_HASH_UNVERIFIED, BADGE_HASH_UNVERIFIED);
        }

        OptionalInstallOutcome(List<String> newlyInstalledPackages, List<String> warnings,
                               String prevDefaultBrowser, boolean mrowserReady,
                               boolean kodiReady, boolean defaultBrowserUpdated,
                               boolean mrowserHashVerified, boolean kodiHashVerified,
                               String mrowserHashBadge, String kodiHashBadge) {
            this.newlyInstalledPackages = Collections.unmodifiableList(new ArrayList<>(newlyInstalledPackages));
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
            this.prevDefaultBrowser = safe(prevDefaultBrowser);
            this.mrowserReady = mrowserReady;
            this.kodiReady = kodiReady;
            this.defaultBrowserUpdated = defaultBrowserUpdated;
            this.mrowserHashVerified = mrowserHashVerified;
            this.kodiHashVerified = kodiHashVerified;
            this.mrowserHashBadge = safe(mrowserHashBadge);
            this.kodiHashBadge = safe(kodiHashBadge);
        }
    }

    static final class DownloadedApk {
        final File file;
        final boolean hashVerified;
        final String hashBadge;

        DownloadedApk(File file, boolean hashVerified, String hashBadge) {
            this.file = file;
            this.hashVerified = hashVerified;
            this.hashBadge = safe(hashBadge);
        }
    }

    /** Returns null when free /data space is sufficient, or a clear user-facing error message otherwise. */
    static String checkOptionalApkSpace(int freeMb, int estimatedInstallMb, String appLabel) {
        String label = (appLabel == null || appLabel.trim().isEmpty()) ? "optional app" : appLabel.trim();
        int neededMb = MIN_OPTIONAL_HEADROOM_MB + Math.max(0, estimatedInstallMb);
        if (freeMb <= 0) {
            return "Could not verify free TV storage (/data); skipped " + label + " to avoid filling TV storage.";
        }
        if (freeMb < neededMb) {
            return "Not enough free TV storage for " + label + " (" + freeMb + " MB free, need " + neededMb + " MB).";
        }
        return null;
    }

    static String parseGitHubAssetDigestSha256(JSONObject asset) {
        if (asset == null) return "";
        String raw = asset.optString("digest", "").trim().toLowerCase(Locale.US);
        if (raw.startsWith("sha256:")) {
            raw = raw.substring("sha256:".length()).trim();
        }
        Matcher m = HEX64.matcher(raw);
        return m.matches() ? m.group(1).toLowerCase(Locale.US) : "";
    }

    static String resolveExpectedSha256(JSONObject asset, Map<String, String> checksumMap, String fileName) {
        String fromDigest = parseGitHubAssetDigestSha256(asset);
        if (!fromDigest.isEmpty()) return fromDigest;
        String fromMap = lookupChecksum(checksumMap, fileName);
        if (fromMap != null && !fromMap.isEmpty()) {
            Matcher m = HEX64.matcher(fromMap.trim().toLowerCase(Locale.US));
            if (m.matches()) return m.group(1).toLowerCase(Locale.US);
        }
        return "";
    }

    static boolean verifySha256ConstantTime(String expectedHex, String actualHex) {
        if (expectedHex == null || actualHex == null) return false;
        String e = expectedHex.trim().toLowerCase(Locale.US);
        String a = actualHex.trim().toLowerCase(Locale.US);
        if (e.length() != 64 || a.length() != 64) return false;
        return MessageDigest.isEqual(
                e.getBytes(StandardCharsets.US_ASCII),
                a.getBytes(StandardCharsets.US_ASCII));
    }

    static String parseOptionalChecksumLink(String dirUrl, String html, String apkFileName) {
        if (dirUrl == null || dirUrl.isEmpty() || html == null || html.isEmpty() || apkFileName == null) return null;
        String base = dirUrl.endsWith("/") ? dirUrl : (dirUrl + "/");
        String[] candidates = {apkFileName + ".sha256", "SHA256SUMS", "SHA256SUMS.txt"};
        String lowerHtml = html.toLowerCase(Locale.US);
        for (String c : candidates) {
            if (lowerHtml.contains("href=\"" + c.toLowerCase(Locale.US) + "\"")
                    || lowerHtml.contains("href='" + c.toLowerCase(Locale.US) + "'")) {
                return base + c;
            }
        }
        return null;
    }

    static String evaluateHashBadge(String expectedSha256) {
        return (expectedSha256 != null && expectedSha256.trim().length() == 64)
                ? BADGE_HASH_VERIFIED : BADGE_HASH_UNVERIFIED;
    }

    static String resolveKodiMirrorDir(String primaryAbi, String abiListCsv) {
        String abi = primaryAbi == null ? "" : primaryAbi.trim().toLowerCase(Locale.US);
        String list = abiListCsv == null ? "" : abiListCsv.trim().toLowerCase(Locale.US);
        if ("arm64-v8a".equals(abi)) return "arm64-v8a";
        if ("armeabi-v7a".equals(abi) || "armeabi".equals(abi)) return "arm";
        if ("x86".equals(abi)) return "x86";
        if ("x86_64".equals(abi)) {
            // Kodi mirrors publish arm64-v8a/arm/x86 (no x86_64 dir); prefer arm64-v8a when supported via abilist.
            if (list.contains("arm64-v8a")) return "arm64-v8a";
            return "x86";
        }
        if (list.contains("arm64-v8a")) return "arm64-v8a";
        if (list.contains("armeabi-v7a")) return "arm";
        if (list.contains("x86")) return "x86";
        return null;
    }

    static String resolveKodiDirectoryUrl(String primaryAbi, String abiListCsv) {
        String dir = resolveKodiMirrorDir(primaryAbi, abiListCsv);
        return dir == null ? null : (KODI_RELEASES_BASE_URL + dir + "/");
    }

    static String parseLatestStableKodiApkUrl(String dirUrl, String html) {
        if (dirUrl == null || dirUrl.isEmpty() || html == null || html.isEmpty()) return null;
        String base = dirUrl.endsWith("/") ? dirUrl : (dirUrl + "/");
        Matcher m = KODI_APK_HREF_PAT.matcher(html);
        String bestFile = null;
        int bestMajor = -1, bestMinor = -1, bestPatch = -1;
        while (m.find()) {
            String file = m.group(1);
            if (file == null || !isSafeAssetName(file)) continue;
            String lower = file.toLowerCase(Locale.US);
            if (lower.contains("_rc") || lower.contains("_beta") || lower.contains("_alpha")
                    || lower.contains("nightly") || lower.contains("-rc")
                    || lower.contains("-beta") || lower.contains("-alpha")) {
                continue;
            }
            int major = parsePositiveInt(m.group(2));
            int minor = parsePositiveInt(m.group(3));
            int patch = m.group(4) != null ? parsePositiveInt(m.group(4)) : 0;
            boolean newer = (major > bestMajor)
                    || (major == bestMajor && minor > bestMinor)
                    || (major == bestMajor && minor == bestMinor && patch > bestPatch);
            if (newer) {
                bestMajor = major;
                bestMinor = minor;
                bestPatch = patch;
                bestFile = file;
            }
        }
        return bestFile == null ? null : (base + bestFile);
    }

    static String parseDefaultBrowserHolder(String roleOutput) {
        if (roleOutput == null || roleOutput.trim().isEmpty()) return "";
        for (String raw : roleOutput.split("[\\s,;]+")) {
            String tok = raw.trim();
            if (TvPersonalizePlan.isValidPackageName(tok)) return tok;
        }
        return "";
    }

    boolean isPackageInstalled(AdbTransport adb, String pkg) {
        if (adb == null || !TvPersonalizePlan.isValidPackageName(pkg)) return false;
        String out = safeShell(adb, "pm path " + pkg + " 2>/dev/null");
        return out != null && out.contains("package:");
    }

    String readDefaultBrowserHolder(AdbTransport adb) {
        if (adb == null) return "";
        String out = safeShell(adb, "cmd role get-role-holders android.app.role.BROWSER 2>/dev/null");
        return parseDefaultBrowserHolder(out);
    }

    OptionalInstallOutcome installAndSetupOptionalApps(
            Context ctx,
            AdbTransport adb,
            boolean wantMrowser,
            boolean wantKodi,
            ProgressListener listener) {
        List<String> newlyInstalled = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        String prevBrowser = "";
        boolean mrowserReady = false;
        boolean kodiReady = false;
        boolean browserUpdated = false;
        boolean mrowserHashVerified = false;
        boolean kodiHashVerified = false;
        String mrowserHashBadge = BADGE_HASH_UNVERIFIED;
        String kodiHashBadge = BADGE_HASH_UNVERIFIED;

        if (adb == null || (!wantMrowser && !wantKodi)) {
            return new OptionalInstallOutcome(newlyInstalled, warnings, prevBrowser, false, false, false);
        }

        File dlDir = new File(ctx != null ? ctx.getCacheDir() : tempDir, "optional_apks");
        if (!dlDir.isDirectory()) dlDir.mkdirs();

        if (wantMrowser) {
            try {
                prevBrowser = readDefaultBrowserHolder(adb);
                boolean installed = isPackageInstalled(adb, TvPersonalizePlan.MROWSER_PKG);
                if (!installed) {
                    int freeMb = parseStorageFreeMb(safeShell(adb, "df -k /data 2>/dev/null || df /data 2>/dev/null"));
                    String spaceErr = checkOptionalApkSpace(freeMb, EST_MROWSER_INSTALL_MB, "mrowser");
                    if (spaceErr != null) {
                        throw new IOException(spaceErr);
                    }
                    emitLog(listener, "Downloading latest mrowser release over HTTPS…");
                    DownloadedApk dl = downloadLatestMrowserApk(dlDir, listener);
                    mrowserHashVerified = dl.hashVerified;
                    mrowserHashBadge = dl.hashBadge;
                    try {
                        emitLog(listener, "Installing mrowser on TV (" + dl.hashBadge + ")…");
                        installApkWithReconnectCheck(adb, TvPersonalizePlan.MROWSER_PKG, dl.file, listener);
                        newlyInstalled.add(TvPersonalizePlan.MROWSER_PKG);
                        installed = true;
                        emitLog(listener, "Installed net.mrowser (" + dl.hashBadge + ").");
                    } finally {
                        safeDelete(dl.file);
                    }
                } else {
                    emitLog(listener, "mrowser is already installed — configuring defaults.");
                }
                if (installed) {
                    mrowserReady = true;
                    browserUpdated = configureMrowserPostInstall(adb, prevBrowser, listener);
                }
            } catch (Exception e) {
                String w = "mrowser setup skipped: " + safeMsg(e);
                warnings.add(w);
                emitLog(listener, "WARN " + w);
            }
        }

        if (wantKodi) {
            try {
                boolean installed = isPackageInstalled(adb, TvPersonalizePlan.KODI_PKG);
                if (!installed) {
                    int freeMb = parseStorageFreeMb(safeShell(adb, "df -k /data 2>/dev/null || df /data 2>/dev/null"));
                    String spaceErr = checkOptionalApkSpace(freeMb, EST_KODI_INSTALL_MB, "Kodi");
                    if (spaceErr != null) {
                        throw new IOException(spaceErr);
                    }
                    String abi = safeShell(adb, "getprop ro.product.cpu.abi");
                    String abilist = safeShell(adb, "getprop ro.product.cpu.abilist");
                    String dirUrl = resolveKodiDirectoryUrl(abi, abilist);
                    if (dirUrl == null) {
                        throw new IOException("No Kodi Android build for ABI '" + abi + "'.");
                    }
                    emitLog(listener, "Resolving latest stable Kodi from " + dirUrl);
                    String html = httpGetTextAnyHttps(dirUrl, 512 * 1024, "text/html");
                    String apkUrl = parseLatestStableKodiApkUrl(dirUrl, html);
                    if (apkUrl == null) {
                        throw new IOException("Could not find a stable Kodi APK at " + dirUrl);
                    }
                    String apkFileName = baseName(apkUrl);
                    String expectedSha = "";
                    String sumUrl = parseOptionalChecksumLink(dirUrl, html, apkFileName);
                    if (sumUrl != null) {
                        try {
                            String sumTxt = httpGetTextAnyHttps(sumUrl, MAX_TEXT_BYTES, "text/plain");
                            Map<String, String> parsed = parseChecksumsFromText(sumTxt);
                            expectedSha = resolveExpectedSha256(null, parsed, apkFileName);
                            if (expectedSha.isEmpty()) {
                                Matcher hm = HEX64.matcher(sumTxt.trim().toLowerCase(Locale.US));
                                if (hm.find()) expectedSha = hm.group(1).toLowerCase(Locale.US);
                            }
                        } catch (Exception ce) {
                            emitLog(listener, "Could not fetch Kodi checksum file: " + safeMsg(ce));
                        }
                    }
                    DownloadedApk dl = downloadOptionalApk(apkUrl, new File(dlDir, "kodi_latest.apk"),
                            MAX_OPTIONAL_APK_BYTES, "Kodi", false, expectedSha, 3, 7, listener);
                    kodiHashVerified = dl.hashVerified;
                    kodiHashBadge = dl.hashBadge;
                    try {
                        emitLog(listener, "Installing Kodi on TV (" + dl.hashBadge + ", may take a minute)…");
                        installApkWithReconnectCheck(adb, TvPersonalizePlan.KODI_PKG, dl.file, listener);
                        newlyInstalled.add(TvPersonalizePlan.KODI_PKG);
                        installed = true;
                        emitLog(listener, "Installed org.xbmc.kodi (" + dl.hashBadge + ").");
                    } finally {
                        safeDelete(dl.file);
                    }
                } else {
                    emitLog(listener, "Kodi is already installed — verifying storage access.");
                }
                if (installed) {
                    kodiReady = true;
                    configureKodiPostInstall(adb, listener);
                }
            } catch (Exception e) {
                String w = "Kodi setup skipped: " + safeMsg(e);
                warnings.add(w);
                emitLog(listener, "WARN " + w);
            }
        }

        return new OptionalInstallOutcome(newlyInstalled, warnings, prevBrowser, mrowserReady, kodiReady,
                browserUpdated, mrowserHashVerified, kodiHashVerified, mrowserHashBadge, kodiHashBadge);
    }

    private DownloadedApk downloadLatestMrowserApk(File dir, ProgressListener listener)
            throws IOException, CancelledException {
        String jsonStr = httpGetText(MROWSER_LATEST_RELEASE_URL, MAX_TEXT_BYTES * 2, "application/vnd.github+json");
        JSONObject release;
        try {
            release = new JSONObject(jsonStr);
        } catch (Exception e) {
            throw new IOException("Invalid JSON from mrowser releases API.", e);
        }
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null || assets.length() == 0) {
            throw new IOException("No downloadable assets found in latest mrowser release.");
        }
        JSONObject chosenAsset = null;
        String chosenUrl = null;
        String chosenName = "";
        String checksumAssetUrl = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a == null) continue;
            String name = a.optString("name", "");
            String lower = name.toLowerCase(Locale.US);
            String url = a.optString("browser_download_url", "");
            if ((lower.equals("sha256sums") || lower.equals("sha256sums.txt") || lower.endsWith(".sha256"))
                    && isAllowedGitHubUrl(url)) {
                checksumAssetUrl = url;
                continue;
            }
            if (name.equalsIgnoreCase("app-release.apk") && isAllowedGitHubUrl(url)) {
                chosenAsset = a;
                chosenUrl = url;
                chosenName = name;
            } else if (chosenUrl == null && lower.endsWith(".apk") && isAllowedGitHubUrl(url)) {
                chosenAsset = a;
                chosenUrl = url;
                chosenName = name;
            }
        }
        if (chosenUrl == null) {
            throw new IOException("No valid HTTPS APK asset found for mrowser.");
        }
        Map<String, String> checksumMap = Collections.emptyMap();
        String expectedSha = parseGitHubAssetDigestSha256(chosenAsset);
        if (expectedSha.isEmpty() && checksumAssetUrl != null) {
            try {
                checksumMap = parseChecksumsFromText(httpGetText(checksumAssetUrl, MAX_TEXT_BYTES, "text/plain"));
                expectedSha = resolveExpectedSha256(chosenAsset, checksumMap, chosenName);
            } catch (Exception ce) {
                emitLog(listener, "Could not fetch mrowser checksum asset: " + safeMsg(ce));
            }
        }
        return downloadOptionalApk(chosenUrl, new File(dir, "mrowser_latest.apk"),
                MAX_APK_BYTES, "mrowser", true, expectedSha, 3, 7, listener);
    }

    private DownloadedApk downloadOptionalApk(String urlStr, File dest, long maxBytes,
                                              String label, boolean githubOnly,
                                              String expectedSha256,
                                              int stepIdx, int stepTotal,
                                              ProgressListener listener)
            throws IOException, CancelledException {
        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        safeDelete(part);
        HttpURLConnection conn = null;
        try {
            conn = githubOnly
                    ? openHttpsWithRedirects(urlStr, "*/*", 8_000, 30_000)
                    : openAnyHttpsWithRedirects(urlStr, "*/*", 8_000, 45_000);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code + " downloading " + label);
            }
            long total = conn.getContentLengthLong();
            if (total > maxBytes) {
                throw new IOException(label + " APK exceeds max allowed size.");
            }
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[32 * 1024];
                long written = 0;
                int lastStepPct = -10;
                int n;
                while ((n = in.read(buf)) != -1) {
                    checkCancelled();
                    written += n;
                    if (written > maxBytes) {
                        throw new IOException(label + " APK exceeded max allowed size.");
                    }
                    out.write(buf, 0, n);
                    if (total > 0) {
                        int pct = (int) ((written * 100L) / total);
                        if (pct >= lastStepPct + 10) {
                            lastStepPct = pct;
                            emitStep(listener, stepIdx, "Setting up optional TV apps",
                                    "Downloading " + label + " (" + pct + "%, " + (written / (1024 * 1024)) + " MB)…",
                                    60 + (pct / 8), stepTotal);
                        }
                    }
                }
                out.flush();
            }
            String expected = expectedSha256 == null ? "" : expectedSha256.trim().toLowerCase(Locale.US);
            boolean verified = false;
            String badge = BADGE_HASH_UNVERIFIED;
            if (!expected.isEmpty()) {
                String actual = sha256Hex(part);
                if (!verifySha256ConstantTime(expected, actual)) {
                    throw new IOException(label + " SHA-256 checksum mismatch (download aborted).");
                }
                verified = true;
                badge = BADGE_HASH_VERIFIED;
                emitLog(listener, "SHA-256 verified for " + label + ".");
            } else {
                emitLog(listener, label + ": " + BADGE_HASH_UNVERIFIED + " (no upstream checksum published).");
            }
            if (dest.exists()) safeDelete(dest);
            if (!part.renameTo(dest)) {
                throw new IOException("Could not finalize downloaded " + label + " APK.");
            }
            emitLog(listener, "Downloaded " + label + " (" + (dest.length() / 1024) + " KB).");
            return new DownloadedApk(dest, verified, badge);
        } catch (IOException | CancelledException e) {
            safeDelete(part);
            throw e;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private boolean configureMrowserPostInstall(AdbTransport adb, String prevBrowser, ProgressListener listener) {
        boolean roleSet = false;
        if (TvPersonalizePlan.MROWSER_PKG.equals(prevBrowser)) {
            emitLog(listener, "net.mrowser is already the default browser.");
            roleSet = true;
        } else {
            String cmdRole = "cmd role add-role-holder android.app.role.BROWSER " + TvPersonalizePlan.MROWSER_PKG;
            if (TvBackupStore.isSafeShellCommand(cmdRole)) {
                AdbTransport.ShellResult r = null;
                try { r = adb.shell(cmdRole); } catch (Exception ignored) {}
                if (r != null && r.isOk()) {
                    roleSet = true;
                    emitLog(listener, "Set net.mrowser as default browser (BROWSER role).");
                } else {
                    // Android 9 fallback
                    String[] fallbacks = {
                            "pm set-default-browser " + TvPersonalizePlan.MROWSER_PKG,
                            "cmd package set-default-browser " + TvPersonalizePlan.MROWSER_PKG
                    };
                    for (String fb : fallbacks) {
                        if (!TvBackupStore.isSafeShellCommand(fb)) continue;
                        try {
                            AdbTransport.ShellResult fr = adb.shell(fb);
                            if (fr != null && fr.isOk()) {
                                roleSet = true;
                                emitLog(listener, "Set net.mrowser as default browser (legacy fallback).");
                                break;
                            }
                        } catch (Exception ignored) {}
                    }
                    if (!roleSet) {
                        emitLog(listener, "Default browser role note: OEM ignored change (non-fatal).");
                    }
                }
            }
        }
        grantBestEffort(adb, "pm grant " + TvPersonalizePlan.MROWSER_PKG + " android.permission.READ_EXTERNAL_STORAGE");
        grantBestEffort(adb, "pm grant " + TvPersonalizePlan.MROWSER_PKG + " android.permission.WRITE_EXTERNAL_STORAGE");
        return roleSet;
    }

    private void configureKodiPostInstall(AdbTransport adb, ProgressListener listener) {
        grantBestEffort(adb, "pm grant " + TvPersonalizePlan.KODI_PKG + " android.permission.READ_EXTERNAL_STORAGE");
        grantBestEffort(adb, "pm grant " + TvPersonalizePlan.KODI_PKG + " android.permission.WRITE_EXTERNAL_STORAGE");
        boolean allFiles = grantBestEffort(adb, "appops set " + TvPersonalizePlan.KODI_PKG + " MANAGE_EXTERNAL_STORAGE allow");
        emitLog(listener, allFiles
                ? "Granted Kodi file/storage access (MANAGE_EXTERNAL_STORAGE)."
                : "Granted best-effort Kodi storage permissions.");
    }

    static boolean isRecoverableInstallDrop(Throwable e) {
        Throwable cur = e;
        int depth = 0;
        while (cur != null && depth < 6) {
            if (cur instanceof java.io.EOFException || cur instanceof java.net.SocketTimeoutException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.US);
                if (lower.contains("eof") || lower.contains("timeout") || lower.contains("timed out")
                        || lower.contains("connection dropped") || lower.contains("connection reset")
                        || lower.contains("broken pipe") || lower.contains("closed")) {
                    return true;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    private void installApkWithReconnectCheck(AdbTransport adb, String pkg, File apk, ProgressListener listener)
            throws IOException {
        try {
            adb.installApk(apk);
        } catch (IOException e) {
            if (!isRecoverableInstallDrop(e)) {
                throw e;
            }
            emitLog(listener, "ADB connection interrupted during " + pkg
                    + " install (e.g. Play Protect prompt) — reconnecting to check status…");
            try {
                adb.connect(5_000, 15_000);
                if (isPackageInstalled(adb, pkg)) {
                    emitLog(listener, "Recovered after reconnect — " + pkg + " is installed.");
                    return;
                }
            } catch (Exception reconErr) {
                emitLog(listener, "Reconnect check failed: " + safeMsg(reconErr));
            }
            throw e;
        }
    }

    private static boolean grantBestEffort(AdbTransport adb, String cmd) {
        if (adb == null || !TvBackupStore.isSafeShellCommand(cmd)) return false;
        try {
            AdbTransport.ShellResult r = adb.shell(cmd);
            return r != null && r.isOk();
        } catch (Exception ignored) {
            return false;
        }
    }

    // ------------------------------------------------------------ HTTP & I/O helpers

    static boolean isAllowedHttpsUrl(String urlStr) {
        try {
            URL u = new URL(urlStr);
            if (!"https".equalsIgnoreCase(u.getProtocol())) return false;
            String host = u.getHost().toLowerCase(Locale.US);
            return !host.isEmpty()
                    && !host.equals("localhost")
                    && !host.equals("127.0.0.1")
                    && !host.equals("::1");
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isAllowedGitHubUrl(String urlStr) {
        try {
            URL u = new URL(urlStr);
            if (!"https".equalsIgnoreCase(u.getProtocol())) return false;
            String host = u.getHost().toLowerCase(Locale.US);
            return host.equals("github.com")
                    || host.equals("api.github.com")
                    || host.endsWith(".githubusercontent.com");
        } catch (Exception e) {
            return false;
        }
    }

    private static HttpURLConnection openHttpsWithRedirects(
            String urlStr, String accept, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        return openHttpsWithRedirectsInternal(urlStr, accept, connectTimeoutMs, readTimeoutMs, true);
    }

    private static HttpURLConnection openAnyHttpsWithRedirects(
            String urlStr, String accept, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        return openHttpsWithRedirectsInternal(urlStr, accept, connectTimeoutMs, readTimeoutMs, false);
    }

    private static HttpURLConnection openHttpsWithRedirectsInternal(
            String urlStr, String accept, int connectTimeoutMs, int readTimeoutMs,
            boolean githubOnly) throws IOException {
        String current = urlStr;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            boolean ok = githubOnly ? isAllowedGitHubUrl(current) : isAllowedHttpsUrl(current);
            if (!ok) {
                throw new IOException(githubOnly
                        ? "Blocked non-GitHub or insecure download URL."
                        : "Blocked insecure non-HTTPS download URL.");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty()) {
                    throw new IOException("Redirect without Location header.");
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many HTTP redirects.");
    }

    private static String httpGetTextAnyHttps(String urlStr, int maxBytes, String accept) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = openAnyHttpsWithRedirects(urlStr, accept, 6_000, 12_000);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream in = conn.getInputStream()) {
                return readUtf8Limited(in, maxBytes);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String httpGetText(String urlStr, int maxBytes, String accept) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = openHttpsWithRedirects(urlStr, accept, 5_000, 8_000);
            int code = conn.getResponseCode();
            if (code == 403 || code == 429) {
                throw new IOException("GitHub rate limit or access error (HTTP " + code + ")");
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("GitHub HTTP " + code);
            }
            try (InputStream in = conn.getInputStream()) {
                return readUtf8Limited(in, maxBytes);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readUtf8Limited(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Response exceeded size limit.");
            }
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private void copyStreamWithLimit(InputStream in, FileOutputStream out, long maxBytes)
            throws IOException, CancelledException {
        byte[] buf = new byte[16 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            checkCancelled();
            total += n;
            if (total > maxBytes) {
                throw new IOException("Asset exceeded maximum allowed size.");
            }
            out.write(buf, 0, n);
        }
        out.flush();
    }

    private static String safeShell(AdbTransport adb, String cmd) {
        try {
            AdbTransport.ShellResult r = adb.shell(cmd);
            return r == null || r.output == null ? "" : r.output.trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isSafeAssetName(String name) {
        return name != null
                && !name.isEmpty()
                && !name.contains("..")
                && !name.contains("/")
                && !name.contains("\\");
    }

    private static String baseName(String path) {
        if (path == null) return "";
        String p = path.trim();
        int idx = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
        return idx >= 0 ? p.substring(idx + 1) : p;
    }

    private static boolean isHexString(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    private static String cleanSetting(String val) {
        if (val == null) return "";
        String v = val.trim();
        return "null".equalsIgnoreCase(v) ? "" : v;
    }

    private static int parsePositiveInt(String s) {
        long v = parsePositiveLong(s);
        return v > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) v;
    }

    private static long parsePositiveLong(String s) {
        if (s == null) return 0;
        try {
            long v = Long.parseLong(s.trim());
            return Math.max(0L, v);
        } catch (Exception e) {
            return 0;
        }
    }

    private static TvSnapshot emptySnapshot() {
        return new TvSnapshot("", "", "", 0, "", 0, 0, 0,
                Collections.emptyList(), Collections.emptyList(), "", "", "", "", "", "");
    }

    private void checkCancelled() throws CancelledException {
        if (cancelled) throw new CancelledException();
    }

    private static void emitStep(ProgressListener l, int idx, String title, String detail, int percent) {
        emitStep(l, idx, title, detail, percent, TOTAL_STEPS);
    }

    private static void emitStep(ProgressListener l, int idx, String title, String detail, int percent, int totalSteps) {
        if (l == null) return;
        try {
            l.onStep(idx, totalSteps, title, detail, Math.max(0, Math.min(100, percent)));
        } catch (Exception ignored) {
        }
    }

    private static void emitLog(ProgressListener l, String line) {
        if (l == null || line == null) return;
        try {
            l.onLog(line);
        } catch (Exception ignored) {
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void safeDelete(File f) {
        try {
            if (f != null && f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String safeMsg(Throwable t) {
        if (t == null) return "unknown error";
        String m = t.getMessage();
        return (m == null || m.trim().isEmpty()) ? t.getClass().getSimpleName() : m.trim();
    }

    static final class CancelledException extends Exception {}
}
