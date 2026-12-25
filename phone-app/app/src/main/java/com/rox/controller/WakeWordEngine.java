package com.rox.controller;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * In-app wake-word listener for "Hey Rox" / "Oye Rox".
 * Active ONLY while the app is open and resumed (zero background battery drain).
 * Prefers silent Android 12+ on-device SpeechRecognizer so no audio leaves the phone before trigger.
 */
final class WakeWordEngine {
    interface Listener {
        void onWake(String trailingCommand);
    }

    private static final String TAG = "RoxWake";
    private static final String WAKE_ALTERNATION =
            "(?:(?:hey|oye|oy|hi|ok|okay|aye|oi|hei|oh|eh|hello|hay|ae|he)\\s+"
                    + "(?:rox|rocks|roks|roxy|roxie|roxx|rax|rux|brox|roksie|rock|rocs|rochs|roxz|roxas|racks|roxs|roxen|roxin)"
                    + "|heyrox|oyerox|hirox|oyrox|herox|arox)";
    static final Pattern WAKE_PATTERN = Pattern.compile(
            "\\b" + WAKE_ALTERNATION + "\\b[,\\s]*(.*)$",
            Pattern.CASE_INSENSITIVE
    );
    static final Pattern LEADING_WAKE_PATTERN = Pattern.compile(
            "^\\s*" + WAKE_ALTERNATION + "\\b[,\\s]*",
            Pattern.CASE_INSENSITIVE
    );

    static String stripLeadingWakeWord(String raw) {
        if (raw == null) return "";
        return LEADING_WAKE_PATTERN.matcher(raw).replaceFirst("").trim();
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private SpeechRecognizer sr;
    private boolean running;
    private boolean paused;
    private boolean listeningNow;
    private boolean forceStandardRecognizer;
    private int consecutiveHardErrors;
    private final Runnable restartRunnable = this::startCycle;

    WakeWordEngine(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    void start() {
        if (running) return;
        running = true;
        paused = false;
        main.postDelayed(restartRunnable, 400);
    }

    void setPaused(boolean p) {
        paused = p;
        if (p) {
            main.removeCallbacks(restartRunnable);
            stopRecognizer();
        } else if (running) {
            main.removeCallbacks(restartRunnable);
            main.postDelayed(restartRunnable, 350);
        }
    }

    void stop() {
        running = false;
        paused = false;
        main.removeCallbacks(restartRunnable);
        stopRecognizer();
    }

    boolean isActive() {
        return running && !paused;
    }

    private void ensureRecognizer() {
        if (sr != null) return;
        if (!forceStandardRecognizer && Build.VERSION.SDK_INT >= 31
                && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) {
            sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx);
        } else if (SpeechRecognizer.isRecognitionAvailable(ctx)) {
            sr = SpeechRecognizer.createSpeechRecognizer(ctx);
        }
        if (sr == null) {
            Log.w(TAG, "No SpeechRecognizer available");
            return;
        }
        sr.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) {
                listeningNow = true;
                consecutiveHardErrors = 0;
            }
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float rmsdB) {}
            @Override public void onBufferReceived(byte[] buffer) {}
            @Override public void onEndOfSpeech() { listeningNow = false; }

            @Override
            public void onError(int error) {
                listeningNow = false;
                if (!running || paused) return;
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    Log.w(TAG, "Mic permission missing; stopping wake listener");
                    running = false;
                    return;
                }
                if (error == SpeechRecognizer.ERROR_NO_MATCH
                        || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    scheduleNext(260);
                    return;
                }
                Log.d(TAG, "onError=" + error + " fallback=" + forceStandardRecognizer);
                consecutiveHardErrors++;
                // Destroy poisoned recognizer instances after hard/busy/server errors so listening never stalls.
                final boolean switchToStandard = !forceStandardRecognizer && consecutiveHardErrors >= 2
                        && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                        || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                        || error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                        || error == SpeechRecognizer.ERROR_CLIENT
                        || error == SpeechRecognizer.ERROR_AUDIO);
                final long delay = (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) ? 1600 : 850;
                main.post(() -> {
                    if (switchToStandard) {
                        forceStandardRecognizer = true;
                        consecutiveHardErrors = 0;
                        Log.i(TAG, "Falling back to standard SpeechRecognizer");
                    }
                    stopRecognizer();
                    scheduleNext(delay);
                });
            }

            @Override
            public void onResults(Bundle results) {
                listeningNow = false;
                if (!checkBundle(results)) scheduleNext(280);
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                checkBundle(partialResults);
            }

            @Override public void onEvent(int eventType, Bundle params) {}
        });
    }

    private boolean checkBundle(Bundle b) {
        if (b == null || !running || paused) return false;
        ArrayList<String> list = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list == null) return false;
        for (String phrase : list) {
            if (phrase == null) continue;
            Matcher m = WAKE_PATTERN.matcher(phrase.trim());
            if (m.find()) {
                final String trailing = m.group(1) == null ? "" : m.group(1).trim();
                paused = true;
                listeningNow = false;
                main.removeCallbacks(restartRunnable);
                Log.d(TAG, "wake triggered");
                // Defer destroy() off the RecognitionListener callback thread so SODA releases AudioRecord cleanly.
                main.post(() -> {
                    stopRecognizer();
                    listener.onWake(trailing);
                });
                return true;
            }
        }
        return false;
    }

    private void scheduleNext(long ms) {
        if (!running || paused) return;
        main.removeCallbacks(restartRunnable);
        main.postDelayed(restartRunnable, ms);
    }

    private void startCycle() {
        if (!running || paused || listeningNow) return;
        try {
            ensureRecognizer();
            if (sr == null) return;
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag());
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            if (!forceStandardRecognizer && Build.VERSION.SDK_INT >= 31
                    && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) {
                intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            }
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            sr.startListening(intent);
        } catch (Exception e) {
            scheduleNext(1500);
        }
    }

    private void stopRecognizer() {
        listeningNow = false;
        if (sr != null) {
            try { sr.stopListening(); } catch (Exception ignored) {}
            try { sr.cancel(); } catch (Exception ignored) {}
            try { sr.destroy(); } catch (Exception ignored) {}
            sr = null;
        }
    }
}
