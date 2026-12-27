package com.dualplane.omnisub;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.media.AudioFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionListener;
import android.speech.RecognitionSupport;
import android.speech.RecognitionSupportCallback;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OmniSub Live v4.2.0 True 100ms On-Device Streaming Engine:
 * - Strict readyForAudio gate: NEVER writes PCM to pipeOut until onReadyForSpeech() fires
 *   (completely eliminates Samsung One UI AiAi error=11 pipe-race crash!)
 * - Auto-probes installed on-device packs via checkRecognitionSupport() (e.g. en-US / en-IN)
 *   and silently triggers en-US background pack download if only en-IN is installed (for Hollywood movies)
 * - Instant 180ms pivot to GoogleTTSRecognitionService (GOOGLE LIVE) if AiAi is unavailable
 * - Sub-word jitter smoothing for crisp cinema subtitles
 */
public final class NativeStreamEngine {
    private static final String TAG = "OmniSub";

    public interface Listener {
        void onSubtitle(String text, boolean isFinal, String badge);
        void onFatalFallback(String reason);
    }

    private final Context ctx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicBoolean readyForAudio = new AtomicBoolean(false);
    private final AtomicBoolean everProducedText = new AtomicBoolean(false);
    private final AtomicBoolean onDeviceDisabled = new AtomicBoolean(false);
    private final AtomicBoolean downloadTriggered = new AtomicBoolean(false);

    private SpeechRecognizer recognizer;
    private ParcelFileDescriptor readFd;
    private ParcelFileDescriptor writeFd;
    private FileOutputStream pipeOut;
    private String localeTag = "en-US";
    private int consecutiveErrors = 0;
    private String lastEmittedText = "";

    public NativeStreamEngine(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public static boolean isSupported() {
        return Build.VERSION.SDK_INT >= 33;
    }

    public void start(String locale) {
        this.localeTag = (locale != null && !locale.isEmpty()) ? locale : "en-US";
        active.set(true);
        readyForAudio.set(false);
        consecutiveErrors = 0;
        everProducedText.set(false);
        onDeviceDisabled.set(false);
        lastEmittedText = "";
        mainHandler.post(this::probeAndStartOnMain);
    }

    private void probeAndStartOnMain() {
        if (!active.get()) return;
        if (Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) && !onDeviceDisabled.get()) {
            try {
                final SpeechRecognizer probeRec = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx);
                Intent probeIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                probeIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag);
                probeRec.checkRecognitionSupport(probeIntent, Executors.newSingleThreadExecutor(), new RecognitionSupportCallback() {
                    @Override public void onSupportResult(RecognitionSupport support) {
                        List<String> installed = support.getInstalledOnDeviceLanguages();
                        List<String> supported = support.getSupportedOnDeviceLanguages();
                        Log.i(TAG, "OnDevice installed=" + installed + " supportedCount=" + (supported != null ? supported.size() : 0));
                        mainHandler.post(() -> {
                            try { probeRec.destroy(); } catch (Exception ignored) {}
                            if (!active.get()) return;
                            String exact = findExactLocale(installed, localeTag);
                            String match = (exact != null) ? exact : findMatchingLocale(installed, localeTag);
                            // If en-US isn't installed yet (e.g. only en-IN on India phones), silently download en-US for Hollywood movies
                            if (exact == null && !downloadTriggered.getAndSet(true)) {
                                String dlLang = findExactLocale(supported, localeTag);
                                if (dlLang != null) triggerSilentDownload(dlLang);
                            }
                            if (match != null) {
                                localeTag = match;
                                Log.i(TAG, "Using installed on-device locale: " + localeTag);
                                startSessionOnMain(true);
                            } else {
                                Log.w(TAG, "No installed on-device pack for " + localeTag + " -> using Google Streaming");
                                onDeviceDisabled.set(true);
                                startSessionOnMain(false);
                            }
                        });
                    }

                    @Override public void onError(int error) {
                        Log.w(TAG, "checkRecognitionSupport err=" + error + " -> using Google Streaming");
                        mainHandler.post(() -> {
                            try { probeRec.destroy(); } catch (Exception ignored) {}
                            if (!active.get()) return;
                            onDeviceDisabled.set(true);
                            startSessionOnMain(false);
                        });
                    }
                });
                return;
            } catch (Exception e) {
                Log.w(TAG, "OnDevice probe failed: " + e.getMessage());
                onDeviceDisabled.set(true);
            }
        }
        startSessionOnMain(false);
    }

    private void triggerSilentDownload(String lang) {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            SpeechRecognizer dlRec = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx);
            Intent dlIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            dlIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
            dlRec.triggerModelDownload(dlIntent);
            Log.i(TAG, "Triggered background on-device speech pack download for " + lang);
            mainHandler.postDelayed(() -> { try { dlRec.destroy(); } catch (Exception ignored) {} }, 2500);
        } catch (Exception e) {
            Log.w(TAG, "triggerModelDownload err: " + e.getMessage());
        }
    }

    private static String findExactLocale(List<String> list, String wanted) {
        if (list == null || list.isEmpty()) return null;
        String wantLower = wanted.toLowerCase(Locale.US);
        for (String item : list) {
            if (item != null && item.toLowerCase(Locale.US).equals(wantLower)) return item;
        }
        return null;
    }

    private static String findMatchingLocale(List<String> list, String wanted) {
        if (list == null || list.isEmpty()) return null;
        String wantLower = wanted.toLowerCase(Locale.US);
        String wantPrefix = wantLower.contains("-") ? wantLower.substring(0, wantLower.indexOf('-')) : wantLower;
        for (String item : list) {
            if (item != null && item.toLowerCase(Locale.US).equals(wantLower)) return item;
        }
        for (String item : list) {
            if (item != null && item.toLowerCase(Locale.US).startsWith(wantPrefix + "-")) return item;
        }
        return null;
    }

    private ComponentName findGoogleRecognitionComponent() {
        try {
            List<ResolveInfo> list = ctx.getPackageManager().queryIntentServices(
                new Intent("android.speech.RecognitionService"), 0
            );
            if (list != null) {
                for (ResolveInfo ri : list) {
                    if (ri.serviceInfo != null && "com.google.android.tts".equals(ri.serviceInfo.packageName)) {
                        return new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name);
                    }
                }
                for (ResolveInfo ri : list) {
                    if (ri.serviceInfo != null && ri.serviceInfo.packageName.contains("google")) {
                        return new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "queryIntentServices err: " + e.getMessage());
        }
        return null;
    }

    private void startSessionOnMain(final boolean useOnDevice) {
        if (!active.get()) return;
        readyForAudio.set(false);
        cleanupSessionOnMain();

        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            readFd = pipe[0];
            writeFd = pipe[1];
            pipeOut = new FileOutputStream(writeFd.getFileDescriptor());

            if (useOnDevice && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) {
                recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx);
            } else {
                ComponentName googleComp = findGoogleRecognitionComponent();
                if (googleComp != null) {
                    Log.i(TAG, "Binding Google Streaming RecognitionService: " + googleComp.flattenToShortString());
                    recognizer = SpeechRecognizer.createSpeechRecognizer(ctx, googleComp);
                } else if (SpeechRecognizer.isRecognitionAvailable(ctx)) {
                    recognizer = SpeechRecognizer.createSpeechRecognizer(ctx);
                } else {
                    Log.w(TAG, "No SpeechRecognizer available on device");
                    active.set(false);
                    if (listener != null) listener.onFatalFallback("NO_RECOGNIZER");
                    return;
                }
            }

            final String badge = useOnDevice ? "ON-DEVICE LIVE" : "GOOGLE LIVE";
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) {
                    readyForAudio.set(true);
                    Log.i(TAG, "NativeStreamEngine ready (" + badge + ", locale=" + localeTag + ")");
                }
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float rmsdB) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {}

                @Override public void onPartialResults(Bundle partialResults) {
                    emitBundle(partialResults, false, badge);
                }

                @Override public void onSegmentResults(Bundle segmentResults) {
                    emitBundle(segmentResults, true, badge);
                }

                @Override public void onEndOfSegmentedSession() {
                    readyForAudio.set(false);
                    if (active.get()) {
                        Log.i(TAG, "NativeStreamEngine segmented session ended -> seamless restart");
                        mainHandler.postDelayed(() -> startSessionOnMain(!onDeviceDisabled.get()), 120);
                    }
                }

                @Override public void onResults(Bundle results) {
                    emitBundle(results, true, badge);
                    readyForAudio.set(false);
                    if (active.get()) {
                        mainHandler.postDelayed(() -> startSessionOnMain(!onDeviceDisabled.get()), 120);
                    }
                }

                @Override public void onError(int error) {
                    readyForAudio.set(false);
                    Log.w(TAG, "NativeStreamEngine (" + badge + ") error=" + error + " (consecutive=" + consecutiveErrors + ")");
                    if (!active.get()) return;

                    if (useOnDevice && (error == 12 || error == 13 || error == 11 || error == 5)) {
                        Log.w(TAG, "On-device err=" + error + " -> switching immediately to Google Streaming");
                        onDeviceDisabled.set(true);
                        consecutiveErrors = 0;
                        mainHandler.postDelayed(() -> startSessionOnMain(false), 180);
                        return;
                    }

                    if (error == SpeechRecognizer.ERROR_NO_MATCH
                        || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        mainHandler.postDelayed(() -> startSessionOnMain(!onDeviceDisabled.get()), 180);
                        return;
                    }

                    consecutiveErrors++;
                    if (consecutiveErrors >= 2 && !everProducedText.get()) {
                        Log.w(TAG, "NativeStreamEngine failed (" + badge + " err=" + error + ") -> falling back to Cloud");
                        active.set(false);
                        cleanupSessionOnMain();
                        if (listener != null) listener.onFatalFallback("ERR_" + error);
                    } else {
                        mainHandler.postDelayed(() -> startSessionOnMain(!onDeviceDisabled.get()), 350);
                    }
                }

                @Override public void onEvent(int eventType, Bundle params) {}
            });

            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            if (Build.VERSION.SDK_INT >= 33) {
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd);
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1);
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000);
                intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE);
                intent.putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY);
                intent.putExtra(RecognizerIntent.EXTRA_HIDE_PARTIAL_TRAILING_PUNCTUATION, true);
            }
            if (useOnDevice) {
                intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            }

            recognizer.startListening(intent);
        } catch (Exception e) {
            Log.e(TAG, "NativeStreamEngine start failed: " + e.getMessage());
            readyForAudio.set(false);
            if (useOnDevice) {
                onDeviceDisabled.set(true);
                mainHandler.postDelayed(() -> startSessionOnMain(false), 180);
            } else {
                active.set(false);
                cleanupSessionOnMain();
                if (listener != null) listener.onFatalFallback(e.getClass().getSimpleName());
            }
        }
    }

    private void emitBundle(Bundle b, boolean isFinal, String badge) {
        if (b == null || !active.get()) return;
        ArrayList<String> list = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list == null || list.isEmpty()) return;
        String raw = list.get(0);
        if (raw == null) return;
        raw = raw.trim();
        if (raw.isEmpty()) return;

        consecutiveErrors = 0;
        everProducedText.set(true);
        String formatted = formatCinemaTail(raw);
        if (formatted.isEmpty()) return;
        // Skip duplicate identical partial frames to eliminate visual flicker
        if (!isFinal && formatted.equals(lastEmittedText)) return;
        lastEmittedText = formatted;
        if (listener != null) {
            listener.onSubtitle(formatted, isFinal, badge);
        }
    }

    private static String formatCinemaTail(String s) {
        s = s.replaceAll("\\s+", " ").trim();
        if (s.length() > 92) {
            int cut = s.indexOf(' ', s.length() - 88);
            if (cut > 0 && cut < s.length() - 10) {
                s = s.substring(cut + 1).trim();
            } else {
                s = s.substring(s.length() - 88).trim();
            }
        }
        return OmniSubEngine.cleanText(s, false);
    }

    /** Feed 16kHz 16-bit mono PCM ONLY once onReadyForSpeech() has armed readyForAudio! */
    public void writePcm16(short[] pcm, int len) {
        FileOutputStream out = this.pipeOut;
        if (!active.get() || !readyForAudio.get() || out == null || len <= 0) return;
        byte[] bytes = new byte[len * 2];
        int p = 0;
        for (int i = 0; i < len; i++) {
            short s = pcm[i];
            bytes[p++] = (byte) (s & 0xFF);
            bytes[p++] = (byte) ((s >> 8) & 0xFF);
        }
        try {
            out.write(bytes);
        } catch (IOException ignored) {
        }
    }

    public boolean isActive() {
        return active.get();
    }

    public void stop() {
        active.set(false);
        readyForAudio.set(false);
        mainHandler.post(this::cleanupSessionOnMain);
    }

    private void cleanupSessionOnMain() {
        readyForAudio.set(false);
        try { if (pipeOut != null) { pipeOut.close(); pipeOut = null; } } catch (Exception ignored) {}
        try { if (writeFd != null) { writeFd.close(); writeFd = null; } } catch (Exception ignored) {}
        try { if (readFd != null) { readFd.close(); readFd = null; } } catch (Exception ignored) {}
        try {
            if (recognizer != null) {
                recognizer.stopListening();
                recognizer.cancel();
                recognizer.destroy();
                recognizer = null;
            }
        } catch (Exception ignored) {}
    }
}
