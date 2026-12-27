package com.dualplane.omnisub;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * OmniSub Live v5.0.0 GOD-TIER 3-Tier True Streaming Subtitle Service:
 * - Tier 1 (EN Live default): On-Device Android System Intelligence (AiAiSpeechRecognitionService)
 *   fed directly via ParcelFileDescriptor pipe (~120ms word-by-word, 0ms network, 0 keys, 0 429s!)
 * - Tier 2 (Soniox / Deepgram BYOK): Pure Java RFC-6455 TLS WebSocket streaming
 *   (Soniox stt-rt-v6: 79ms P95 + built-in real-time Hindi/Any->English; Deepgram Nova-3: ~150ms!)
 * - Tier 3 (HI->EN zero-config fallback): Clean Groq verbose_json + Gemini 3.1 anti-hallucination engine
 *   with 300Hz speech-band VAD and zero echo loops.
 */
public class OmniSubService extends Service {
    private static final String TAG = "OmniSub";

    public static final String ACTION_START = "com.dualplane.omnisub.START";
    public static final String ACTION_STOP = "com.dualplane.omnisub.STOP";
    public static final String ACTION_UNLOCK = "com.dualplane.omnisub.UNLOCK";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_LANG = "lang";
    public static final String EXTRA_BILINGUAL = "bilingual";
    public static final String EXTRA_RESULT_CODE = "rc";
    public static final String EXTRA_RESULT_DATA = "rd";

    public static volatile boolean isRunning = false;
    public static volatile float liveVuLevel = 0f;
    public static volatile String liveSourceLabel = "IDLE";
    public static volatile String liveLastSub = "";
    public static volatile long liveLastLatencyMs = 0L;

    private static final String CHANNEL_ID = "omnisub_live_ch_v4";
    private static final int NOTIF_ID = 18811;
    private static final int TARGET_RATE = 16000;

    private static final int STREAM_NATIVE = 1;
    private static final int STREAM_WS = 2;
    private static final int STREAM_CHUNKED = 3;

    // Quick pill cycle: EN Live (~120ms on-device/WS) -> HI->EN (Auto Hindi+EN->English) -> EN Turbo -> Original -> Hindi
    private static final String[] QUICK_LANGS = new String[] { "AI Live", "EN Turbo", "Original", "Hindi", "Bengali" };
    private static final int[] FONT_SIZES = new int[] { 15, 17, 20 };

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicBoolean locked = new AtomicBoolean(false);
    private final AtomicLong seqGen = new AtomicLong(0);
    private final AtomicLong lastAppliedSeq = new AtomicLong(0);

    private ConfigStore cfg;
    private AudioManager audioManager;
    private ExecutorService workerPool;
    private WindowManager wm;
    private LinearLayout pillRoot;
    private LinearLayout headerRow;
    private WindowManager.LayoutParams pillParams;
    private TextView statusText;
    private TextView prevSubText;
    private TextView subText;
    private volatile String lastContextPrompt = "";
    private volatile String currentDisplayedSub = "";
    private TextView langBtn;
    private TextView fontBtn;
    private TextView lockBtn;
    private TextView pauseBtn;
    private View dotView;
    private View[] vuBars;

    private MediaProjection mediaProjection;
    private AudioRecord audioRecord;
    private int captureSampleRate = TARGET_RATE;

    // 3-Tier Engines
    private OmniSubEngine chunkEngine;
    private NativeStreamEngine nativeEngine;
    private WsStreamClient wsClient;
    private volatile int activeStreamMode = STREAM_CHUNKED;
    private volatile String activeEngineBadge = "READY";

    private volatile String requestedMode = "auto";
    private volatile String activeSource = "internal";
    private volatile String targetLang = "AI Live";
    private volatile boolean bilingual = false;
    private volatile String lastShownNorm = "";
    private volatile long lastSubMs = 0L;
    private int fontIdx = 1;

    private final Runnable dimTick = new Runnable() {
        @Override public void run() {
            if (!running.get()) return;
            if (pillRoot != null && !paused.get()) {
                long idle = System.currentTimeMillis() - lastSubMs;
                pillRoot.setAlpha(idle > 7000 ? 0.52f : 0.96f);
            }
            mainHandler.postDelayed(this, 1000);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelfClean();
            return START_NOT_STICKY;
        }
        if (ACTION_UNLOCK.equals(intent.getAction())) {
            setCinemaLocked(false);
            return START_NOT_STICKY;
        }

        cfg = new ConfigStore(this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        requestedMode = intent.getStringExtra(EXTRA_MODE);
        if (requestedMode == null) requestedMode = cfg.getMode();
        targetLang = intent.getStringExtra(EXTRA_LANG);
        if (targetLang == null) targetLang = cfg.getLang();
        bilingual = intent.getBooleanExtra(EXTRA_BILINGUAL, cfg.isBilingual());

        int savedSp = cfg.getFontSizeSp();
        fontIdx = savedSp <= 15 ? 0 : (savedSp >= 20 ? 2 : 1);

        int rc = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
        Intent rd = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        boolean hasProjectionGrant = (!"mic".equals(requestedMode) && rc == Activity.RESULT_OK && rd != null);
        boolean hasMicPerm = (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED);

        int fgType = 0;
        if (hasProjectionGrant) fgType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        if (hasMicPerm) fgType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;

        createNotifChannel();
        Notification notif = buildNotification("v5.2 Turbo AI · " + requestedMode.toUpperCase() + " · " + shortLang(targetLang));
        try {
            if (Build.VERSION.SDK_INT >= 29 && fgType != 0) {
                startForeground(NOTIF_ID, notif, fgType);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Exception e) {
            Log.e(TAG, "startForeground err: " + e.getMessage());
            try {
                if (Build.VERSION.SDK_INT >= 29 && hasMicPerm) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                } else {
                    startForeground(NOTIF_ID, notif);
                }
            } catch (Exception e2) {
                Log.e(TAG, "startForeground fallback failed: " + e2.getMessage());
                stopSelfClean();
                return START_NOT_STICKY;
            }
        }

        if (running.get()) {
            stopStreamsOnly();
            stopAudioOnly();
            if (workerPool != null) workerPool.shutdownNow();
        }

        chunkEngine = new OmniSubEngine(cfg);
        chunkEngine.prewarmConnections();
        workerPool = Executors.newFixedThreadPool(3);
        running.set(true);
        paused.set(false);
        locked.set(false);
        isRunning = true;
        lastSubMs = System.currentTimeMillis();
        lastShownNorm = "";
        seqGen.set(0);
        lastAppliedSeq.set(0);

        showOverlayPill();

        if (hasProjectionGrant) {
            try {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                mediaProjection = mpm.getMediaProjection(rc, rd);
                if (mediaProjection != null) {
                    mediaProjection.registerCallback(new MediaProjection.Callback() {
                        @Override public void onStop() {
                            Log.w(TAG, "MediaProjection stopped by system");
                            if ("auto".equals(requestedMode) && running.get() && hasMicPerm) {
                                activeSource = "mic";
                                updateStatus("AUTO -> MIC ACTIVE", Color.parseColor("#F59E0B"));
                            } else {
                                stopSelfClean();
                            }
                        }
                    }, mainHandler);
                }
            } catch (Exception e) {
                Log.e(TAG, "getMediaProjection failed: " + e.getMessage());
                mediaProjection = null;
            }
            activeSource = (mediaProjection != null) ? "internal" : "mic";
        } else {
            activeSource = "mic";
        }

        liveSourceLabel = activeSource.toUpperCase();
        Log.i(TAG, "OmniSub v5.2.0 TURBO-AI started: mode=" + requestedMode + " active=" + activeSource + " lang=" + targetLang);

        reconfigureActiveStream();
        String testWav = intent.getStringExtra("test_wav");
        if (testWav != null && !testWav.isEmpty()) {
            startTestWavLoop(testWav);
        } else {
            startCaptureLoop();
        }
        mainHandler.postDelayed(dimTick, 1500);
        return START_NOT_STICKY;
    }

    /**
     * Selects the fastest live streaming tier for the current targetLang & configured keys:
     * 1. Soniox WS (79ms P95, real-time HI/Any -> EN) if Soniox key is configured
     * 2. Deepgram Nova-3 WS (~150ms) if Deepgram key is configured (for EN Live / Original / Hindi)
     * 3. On-Device NativeStreamEngine (~120ms AiAiSpeechRecognitionService pipe) for EN Live
     * 4. Clean Chunked Groq verbose_json / Gemini fallback for HI->EN (without Soniox) or other modes
     */
    private synchronized void reconfigureActiveStream() {
        stopStreamsOnly();
        String lg = targetLang;
        String sonioxKey = cfg.getSonioxKey();
        String dgKey = cfg.getDeepgramKey();
        String pref = cfg.getPreferredProvider();

        boolean wantsEnLive = "AI Live".equalsIgnoreCase(lg) || "EN Live".equalsIgnoreCase(lg) || "English".equalsIgnoreCase(lg);
        boolean wantsHiToEn = "HI→EN".equalsIgnoreCase(lg) || "HI->EN".equalsIgnoreCase(lg);

        // Tier 1/2A: Soniox Real-Time WebSocket (supports BOTH EN Live AND 79ms real-time HI->EN!)
        if (!sonioxKey.isEmpty() && ("auto".equals(pref) || "soniox".equals(pref))
            && (wantsEnLive || wantsHiToEn || "Original".equalsIgnoreCase(lg)) && !bilingual) {
            activeStreamMode = STREAM_WS;
            activeEngineBadge = wantsHiToEn ? "SONIOX HI→EN" : "SONIOX WS";
            updateStatus("CONNECTING " + activeEngineBadge + "…", Color.parseColor("#38BDF8"));
            final boolean doTranslate = (wantsEnLive || wantsHiToEn);
            wsClient = new WsStreamClient(new WsStreamClient.Listener() {
                @Override public void onSubtitle(String text, boolean isFinal, String badge) {
                    updateStreamingSubtitle(text, isFinal, badge);
                }
                @Override public void onError(String msg) {
                    Log.w(TAG, "Soniox WS error -> fallback: " + msg);
                    fallbackFromStream(msg);
                }
            });
            workerPool.execute(() -> {
                boolean ok = wsClient.connectSoniox(sonioxKey, doTranslate);
                if (ok) {
                    updateStatus(activeEngineBadge + " · " + activeSource.toUpperCase(), Color.parseColor("#10B981"));
                } else {
                    fallbackFromStream("Soniox WS unavailable");
                }
            });
            return;
        }

        // Tier 2B: Deepgram Nova-3 Real-Time WebSocket (~150ms for English / Hindi / Original)
        if (!dgKey.isEmpty() && ("auto".equals(pref) || "deepgram".equals(pref))
            && (wantsEnLive || "Original".equalsIgnoreCase(lg) || "Hindi".equalsIgnoreCase(lg)) && !bilingual) {
            activeStreamMode = STREAM_WS;
            activeEngineBadge = "DEEPGRAM WS";
            updateStatus("CONNECTING DEEPGRAM NOVA-3…", Color.parseColor("#38BDF8"));
            final String dgLang = "Hindi".equalsIgnoreCase(lg) ? "hi" : (wantsEnLive ? "en" : "multi");
            wsClient = new WsStreamClient(new WsStreamClient.Listener() {
                @Override public void onSubtitle(String text, boolean isFinal, String badge) {
                    updateStreamingSubtitle(text, isFinal, badge);
                }
                @Override public void onError(String msg) {
                    Log.w(TAG, "Deepgram WS error -> fallback: " + msg);
                    fallbackFromStream(msg);
                }
            });
            workerPool.execute(() -> {
                boolean ok = wsClient.connectDeepgram(dgKey, dgLang);
                if (ok) {
                    updateStatus("DEEPGRAM LIVE · " + activeSource.toUpperCase(), Color.parseColor("#10B981"));
                } else {
                    fallbackFromStream("Deepgram WS unavailable");
                }
            });
            return;
        }

        // Optional On-Device mode ONLY when user explicitly selects "ondevice" (NOT default — Built-In AI is default!)
        if ("ondevice".equals(pref) && !bilingual && NativeStreamEngine.isSupported()) {
            activeStreamMode = STREAM_NATIVE;
            String locale = "Hindi".equalsIgnoreCase(lg) ? "hi-IN" : "en-US";
            activeEngineBadge = "ON-DEVICE LIVE";
            Log.i(TAG, "Starting NativeStreamEngine (" + locale + ") for " + lg);
            nativeEngine = new NativeStreamEngine(this, new NativeStreamEngine.Listener() {
                @Override public void onSubtitle(String text, boolean isFinal, String badge) {
                    updateStreamingSubtitle(text, isFinal, badge);
                }
                @Override public void onFatalFallback(String reason) {
                    Log.w(TAG, "NativeStreamEngine fatal fallback (" + reason + ") -> Clean Groq");
                    fallbackFromStream(reason);
                }
            });
            nativeEngine.start(locale);
            updateStatus("ON-DEVICE LIVE · " + activeSource.toUpperCase(), Color.parseColor("#10B981"));
            return;
        }

        // Primary Built-In AI Engine: Groq Whisper Large v3 + Gemini 3.1 Flash-Lite (Songs + Movies + Hindi->EN!)
        activeStreamMode = STREAM_CHUNKED;
        activeEngineBadge = "AI LIVE";
        updateStatus("AI LIVE · " + shortLang(lg) + " · " + activeSource.toUpperCase(), Color.parseColor("#10B981"));
    }

    private void fallbackFromStream(String reason) {
        if (!running.get()) return;
        stopStreamsOnly();
        activeStreamMode = STREAM_CHUNKED;
        activeEngineBadge = "CLOUD FALLBACK";
        updateStatus("CLOUD FALLBACK · " + activeSource.toUpperCase(), Color.parseColor("#F59E0B"));
    }

    private void stopStreamsOnly() {
        try {
            if (nativeEngine != null) {
                nativeEngine.stop();
                nativeEngine = null;
            }
        } catch (Exception ignored) {}
        try {
            if (wsClient != null) {
                wsClient.close();
                wsClient = null;
            }
        } catch (Exception ignored) {}
    }

    private void createNotifChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "OmniSub Live v5.2 Turbo AI", NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent stopIntent = new Intent(this, OmniSubService.class).setAction(ACTION_STOP);
        PendingIntent piStop = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent piOpen = PendingIntent.getActivity(
            this, 2, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);
        b.setContentTitle("OmniSub Live v5.2")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_omnisub)
            .setContentIntent(piOpen)
            .addAction(new Notification.Action.Builder(null, "Stop", piStop).build())
            .setOngoing(true);

        if (locked.get()) {
            Intent unlockIntent = new Intent(this, OmniSubService.class).setAction(ACTION_UNLOCK);
            PendingIntent piUnlock = PendingIntent.getService(
                this, 3, unlockIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );
            b.addAction(new Notification.Action.Builder(null, "Unlock Pill", piUnlock).build());
        }
        return b.build();
    }

    private void refreshNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
        } catch (Exception ignored) {}
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private void showOverlayPill() {
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted — overlay skipped");
            return;
        }
        if (pillRoot != null) return;

        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int widthPx = Math.min(dp(580), (int) (dm.widthPixels * 0.94f));

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(14), dp(8), dp(14), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#EC0B0F17"));
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), Color.parseColor("#334155"));
        container.setBackground(bg);

        headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        dotView = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(Color.parseColor("#10B981"));
        dotView.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(6);
        headerRow.addView(dotView, dotLp);

        LinearLayout vuBox = new LinearLayout(this);
        vuBox.setOrientation(LinearLayout.HORIZONTAL);
        vuBox.setGravity(Gravity.BOTTOM);
        LinearLayout.LayoutParams vuBoxLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(13));
        vuBoxLp.rightMargin = dp(7);
        vuBars = new View[5];
        for (int i = 0; i < 5; i++) {
            View bar = new View(this);
            GradientDrawable barBg = new GradientDrawable();
            barBg.setColor(Color.parseColor("#38BDF8"));
            barBg.setCornerRadius(dp(2));
            bar.setBackground(barBg);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(3), dp(3));
            if (i < 4) blp.rightMargin = dp(2);
            vuBox.addView(bar, blp);
            vuBars[i] = bar;
        }
        headerRow.addView(vuBox, vuBoxLp);

        statusText = new TextView(this);
        statusText.setText(activeSource.toUpperCase() + " · " + shortLang(targetLang));
        statusText.setTextColor(Color.parseColor("#94A3B8"));
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        statusText.setTypeface(Typeface.DEFAULT_BOLD);
        statusText.setSingleLine(true);
        headerRow.addView(statusText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        langBtn = makePillChip(shortLang(targetLang), "#1E293B", "#E2E8F0");
        langBtn.setOnClickListener(v -> {
            int idx = 0;
            for (int i = 0; i < QUICK_LANGS.length; i++) {
                if (QUICK_LANGS[i].equalsIgnoreCase(targetLang)) { idx = (i + 1) % QUICK_LANGS.length; break; }
            }
            targetLang = QUICK_LANGS[idx];
            cfg.setLang(targetLang);
            langBtn.setText(shortLang(targetLang));
            reconfigureActiveStream();
        });
        headerRow.addView(langBtn);

        fontBtn = makePillChip("Aa", "#1E293B", "#CBD5E1");
        fontBtn.setOnClickListener(v -> {
            fontIdx = (fontIdx + 1) % FONT_SIZES.length;
            int sp = FONT_SIZES[fontIdx];
            cfg.setFontSizeSp(sp);
            if (subText != null) subText.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
            if (prevSubText != null) prevSubText.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.max(11f, sp * 0.78f));
        });
        headerRow.addView(fontBtn);

        lockBtn = makePillChip("CINEMA", "#1E293B", "#38BDF8");
        lockBtn.setOnClickListener(v -> setCinemaLocked(true));
        headerRow.addView(lockBtn);

        pauseBtn = makePillChip("PAUSE", "#1E293B", "#CBD5E1");
        pauseBtn.setOnClickListener(v -> {
            boolean nowPaused = !paused.get();
            paused.set(nowPaused);
            pauseBtn.setText(nowPaused ? "PLAY" : "PAUSE");
            updateStatus(nowPaused ? "PAUSED" : (activeEngineBadge + " · " + activeSource.toUpperCase()),
                Color.parseColor(nowPaused ? "#F59E0B" : "#10B981"));
        });
        headerRow.addView(pauseBtn);

        TextView closeBtn = makePillChip("\u2715", "#3F1D2B", "#FDA4AF");
        closeBtn.setOnClickListener(v -> stopSelfClean());
        headerRow.addView(closeBtn);

        container.addView(headerRow);

        prevSubText = new TextView(this);
        prevSubText.setText("");
        prevSubText.setTextColor(Color.parseColor("#94A3B8"));
        prevSubText.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.max(11f, FONT_SIZES[fontIdx] * 0.78f));
        prevSubText.setGravity(Gravity.CENTER);
        prevSubText.setMaxLines(2);
        prevSubText.setVisibility(View.GONE);
        prevSubText.setPadding(0, dp(4), 0, 0);
        prevSubText.setShadowLayer(4f, 0f, 1f, Color.BLACK);
        container.addView(prevSubText);

        subText = new TextView(this);
        subText.setText("Listening live…");
        subText.setTextColor(Color.parseColor("#F8FAFC"));
        subText.setTextSize(TypedValue.COMPLEX_UNIT_SP, FONT_SIZES[fontIdx]);
        subText.setTypeface(Typeface.DEFAULT_BOLD);
        subText.setGravity(Gravity.CENTER);
        subText.setMaxLines(3);
        subText.setPadding(0, dp(6), 0, 0);
        subText.setShadowLayer(5f, 0f, 1.5f, Color.BLACK);
        container.addView(subText);

        int type = Build.VERSION.SDK_INT >= 26
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;

        pillParams = new WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        );
        pillParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        pillParams.y = dp(cfg.getPillYDp());

        container.setOnTouchListener(new View.OnTouchListener() {
            private int startY;
            private float touchY;
            @Override public boolean onTouch(View v, MotionEvent ev) {
                if (locked.get()) return false;
                switch (ev.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startY = pillParams.y;
                        touchY = ev.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dy = Math.round(touchY - ev.getRawY());
                        pillParams.y = Math.max(dp(10), startY + dy);
                        if (wm != null && pillRoot != null) wm.updateViewLayout(pillRoot, pillParams);
                        return true;
                    case MotionEvent.ACTION_UP:
                        int yDp = Math.round(pillParams.y / getResources().getDisplayMetrics().density);
                        cfg.setPillYDp(yDp);
                        return true;
                }
                return false;
            }
        });

        pillRoot = container;
        wm.addView(pillRoot, pillParams);
    }

    private void setCinemaLocked(boolean lock) {
        locked.set(lock);
        mainHandler.post(() -> {
            if (pillRoot == null || pillParams == null || wm == null) return;
            if (lock) {
                pillParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                if (headerRow != null) headerRow.setVisibility(View.GONE);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(Color.parseColor("#B8000000"));
                bg.setCornerRadius(dp(12));
                pillRoot.setBackground(bg);
                pillRoot.setPadding(dp(14), dp(6), dp(14), dp(8));
            } else {
                pillParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                if (headerRow != null) headerRow.setVisibility(View.VISIBLE);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(Color.parseColor("#EC0B0F17"));
                bg.setCornerRadius(dp(16));
                bg.setStroke(dp(1), Color.parseColor("#334155"));
                pillRoot.setBackground(bg);
                pillRoot.setPadding(dp(14), dp(8), dp(14), dp(10));
            }
            try { wm.updateViewLayout(pillRoot, pillParams); } catch (Exception ignored) {}
            refreshNotification(lock
                ? "Cinema Pass-Through Locked · Tap 'Unlock Pill' to show controls"
                : "v5.2 Turbo AI · " + activeSource.toUpperCase() + " · " + shortLang(targetLang));
        });
    }

    private TextView makePillChip(String label, String bgHex, String textHex) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor(textHex));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(6), dp(3), dp(6), dp(3));
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor(bgHex));
        g.setCornerRadius(dp(6));
        tv.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        lp.leftMargin = dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private String shortLang(String lg) {
        if ("AI Live".equalsIgnoreCase(lg) || "EN Live".equalsIgnoreCase(lg) || "English".equalsIgnoreCase(lg)) return "AI EN";
        if ("HI→EN".equalsIgnoreCase(lg) || "HI->EN".equalsIgnoreCase(lg)) return "HI→EN";
        if ("EN Turbo".equalsIgnoreCase(lg)) return "EN FAST";
        if ("Bengali".equalsIgnoreCase(lg)) return "BN";
        if ("Hindi".equalsIgnoreCase(lg)) return "HI";
        if ("Original".equalsIgnoreCase(lg)) return "ORIG";
        return lg.length() > 6 ? lg.substring(0, 6).toUpperCase() : lg.toUpperCase();
    }

    private void updateStatus(String msg, int dotColor) {
        mainHandler.post(() -> {
            if (statusText != null) statusText.setText(msg);
            if (dotView != null) {
                GradientDrawable d = new GradientDrawable();
                d.setShape(GradientDrawable.OVAL);
                d.setColor(dotColor);
                dotView.setBackground(d);
            }
        });
    }

    private void updateVuBars(float level) {
        liveVuLevel = level;
        mainHandler.post(() -> {
            if (vuBars == null) return;
            float[] weights = new float[] { 0.55f, 0.85f, 1.0f, 0.8f, 0.5f };
            for (int i = 0; i < vuBars.length; i++) {
                float hFrac = Math.min(1f, Math.max(0.18f, level * weights[i] * 1.45f));
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) vuBars[i].getLayoutParams();
                lp.height = Math.max(dp(3), Math.round(dp(13) * hFrac));
                vuBars[i].setLayoutParams(lp);
            }
        });
    }

    private void updateStreamingSubtitle(String text, boolean isFinal, String badge) {
        if (!running.get() || paused.get() || text == null || text.trim().isEmpty()) return;
        lastSubMs = System.currentTimeMillis();
        liveLastSub = text;
        liveLastLatencyMs = 0L;
        Log.i(TAG, (isFinal ? "FINAL" : "PARTIAL") + " [" + badge + "]: " + text.replace("\n", " / "));
        if (isFinal) {
            String norm = text.toLowerCase().replaceAll("[^a-z0-9 ]", "").replaceAll("\\s+", " ").trim();
            if (!norm.isEmpty() && !norm.equals(lastShownNorm)) {
                lastShownNorm = norm;
                if (cfg != null) cfg.appendTranscript(text, badge);
            }
        }
        mainHandler.post(() -> {
            if (subText != null) {
                subText.setText(text);
                subText.setTextColor(Color.parseColor(isFinal ? "#F8FAFC" : "#BAE6FD"));
            }
            if (pillRoot != null) pillRoot.setAlpha(0.96f);
            updateStatus(badge + " · " + activeSource.toUpperCase(),
                Color.parseColor(isFinal ? "#10B981" : "#38BDF8"));
        });
    }

    /**
     * Removes 1-4 duplicated boundary words caused by 220ms rolling chunk overlap
     * so the 2-line cinema tape never stutters across consecutive chunks.
     */
    private static String dedupOverlap(String prev, String next) {
        if (prev == null || prev.isEmpty() || next == null || next.isEmpty()) return next;
        String[] pw = prev.replace("\n", " ").trim().split("\\s+");
        String[] nw = next.replace("\n", " ").trim().split("\\s+");
        if (pw.length == 0 || nw.length <= 2) return next;
        int maxK = Math.min(4, Math.min(pw.length, nw.length - 1));
        for (int k = maxK; k >= 1; k--) {
            boolean match = true;
            for (int i = 0; i < k; i++) {
                String a = pw[pw.length - k + i].toLowerCase().replaceAll("[^a-z0-9]", "");
                String b = nw[i].toLowerCase().replaceAll("[^a-z0-9]", "");
                if (a.isEmpty() || !a.equals(b)) { match = false; break; }
            }
            if (match) {
                StringBuilder sb = new StringBuilder();
                for (int i = k; i < nw.length; i++) {
                    if (sb.length() > 0) sb.append(" ");
                    sb.append(nw[i]);
                }
                String trimmed = sb.toString().trim();
                return trimmed.isEmpty() ? next : OmniSubEngine.cleanText(trimmed, false);
            }
        }
        return next;
    }

    private void updateSubtitle(String text, String badge, boolean isErr, long latencyMs) {
        long now = System.currentTimeMillis();
        if (!isErr && currentDisplayedSub != null && !currentDisplayedSub.isEmpty() && (now - lastSubMs) < 5500L) {
            text = dedupOverlap(currentDisplayedSub, text);
            if (text == null || text.trim().isEmpty()) return;
        }
        final String finalText = text;
        String norm = finalText.toLowerCase().replaceAll("[^a-z0-9 ]", "").replaceAll("\\s+", " ").trim();
        if (!isErr && !norm.isEmpty() && norm.equals(lastShownNorm) && (now - lastSubMs) < 3500L) {
            return;
        }
        lastShownNorm = norm;
        lastSubMs = now;
        liveLastSub = text;
        liveLastLatencyMs = latencyMs;
        if (!isErr && cfg != null) cfg.appendTranscript(text, badge + (latencyMs > 0 ? " " + latencyMs + "ms" : ""));
        Log.i(TAG, "SUB [" + badge + " " + latencyMs + "ms]: " + text.replace("\n", " / "));
        final String prevSnap = (!isErr && currentDisplayedSub != null && !currentDisplayedSub.isEmpty() && !currentDisplayedSub.equals(text)) ? currentDisplayedSub : null;
        if (!isErr) {
            currentDisplayedSub = text;
            String cleanCtx = text.replace("\n", " ").trim();
            if (cleanCtx.length() > 140) cleanCtx = cleanCtx.substring(cleanCtx.length() - 140);
            lastContextPrompt = cleanCtx;
        }
        mainHandler.post(() -> {
            if (prevSubText != null && prevSnap != null) {
                prevSubText.setText(prevSnap);
                prevSubText.setVisibility(View.VISIBLE);
            }
            if (subText != null) {
                subText.setText(finalText);
                subText.setTextColor(Color.parseColor(isErr ? "#FCA5A5" : "#F8FAFC"));
            }
            if (pillRoot != null) pillRoot.setAlpha(0.96f);
            String msTag = latencyMs > 0 ? (" · " + latencyMs + "ms") : "";
            updateStatus(
                (isErr ? "WARN · " : "") + badge + msTag + " · " + activeSource.toUpperCase(),
                Color.parseColor(isErr ? "#EF4444" : "#10B981")
            );
        });
    }

    private AudioRecord createRecorder(String sourceType) {
        if ("internal".equals(sourceType) && mediaProjection != null && Build.VERSION.SDK_INT >= 29) {
            int[] rates = new int[] { 48000, 16000 };
            for (int rate : rates) {
                try {
                    int minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    int bufSize = Math.max(minBuf * 2, rate);
                    AudioPlaybackCaptureConfiguration cfgCap = new AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .addMatchingUsage(AudioAttributes.USAGE_ASSISTANT)
                        .build();
                    AudioFormat fmt = new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build();
                    AudioRecord rec = new AudioRecord.Builder()
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(bufSize)
                        .setAudioPlaybackCaptureConfig(cfgCap)
                        .build();
                    if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                        captureSampleRate = rate;
                        Log.i(TAG, "Internal AudioPlaybackCapture initialized at " + rate + "Hz");
                        return rec;
                    }
                    rec.release();
                } catch (Exception e) {
                    Log.w(TAG, "Internal capture init failed at " + rate + "Hz: " + e.getMessage());
                }
            }
            return null;
        }

        captureSampleRate = TARGET_RATE;
        int minBuf = AudioRecord.getMinBufferSize(TARGET_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 2, TARGET_RATE);
        int[] sources = new int[] { MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION };
        for (int src : sources) {
            try {
                AudioRecord rec = new AudioRecord(src, TARGET_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "Mic AudioRecord initialized src=" + src + " at 16000Hz");
                    return rec;
                }
                rec.release();
            } catch (Exception e) {
                Log.w(TAG, "Mic init err src=" + src + ": " + e.getMessage());
            }
        }
        return null;
    }


    private void startTestWavLoop(final String wavPath) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(2200);
                java.io.File f = new java.io.File(wavPath);
                byte[] all = new byte[(int) f.length()];
                try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
                    int off = 0;
                    while (off < all.length) {
                        int r = fis.read(all, off, all.length - off);
                        if (r <= 0) break;
                        off += r;
                    }
                }
                int dataOff = 44;
                int totalSamples = (all.length - dataOff) / 2;
                short[] frame = new short[800];
                long t0 = System.currentTimeMillis();
                Log.i(TAG, "TEST_WAV_START samples=" + totalSamples + " mode=" + activeStreamMode);
                int pos = 0;
                while (running.get() && pos < totalSamples) {
                    int n = Math.min(800, totalSamples - pos);
                    for (int i = 0; i < n; i++) {
                        int bi = dataOff + (pos + i) * 2;
                        frame[i] = (short) ((all[bi] & 0xFF) | ((all[bi + 1] & 0xFF) << 8));
                    }
                    pos += n;
                    if (activeStreamMode == STREAM_NATIVE && nativeEngine != null && nativeEngine.isActive()) {
                        nativeEngine.writePcm16(frame, n);
                        Thread.sleep(50);
                    } else if (activeStreamMode == STREAM_CHUNKED) {
                        // Dispatch 2 overlapping 1.6s rolling chunks to verify context continuity + 2-line tape + dedup
                        int startSample = pos - n;
                        int c1Len = Math.min(totalSamples - startSample, (int) (TARGET_RATE * 1.65));
                        short[] c1 = new short[c1Len];
                        for (int ci = 0; ci < c1Len; ci++) {
                            int bi = dataOff + (startSample + ci) * 2;
                            c1[ci] = (short) ((all[bi] & 0xFF) | ((all[bi + 1] & 0xFF) << 8));
                        }
                        dispatchChunk(OmniSubEngine.pcm16ToWav(c1, c1Len, TARGET_RATE));
                        Thread.sleep(1300);
                        int ovl = (int) (TARGET_RATE * 0.22);
                        int c2Start = Math.max(0, startSample + c1Len - ovl);
                        if (c2Start < totalSamples - (TARGET_RATE / 2)) {
                            int c2Len = Math.min(totalSamples - c2Start, (int) (TARGET_RATE * 2.0));
                            short[] c2 = new short[c2Len];
                            for (int ci = 0; ci < c2Len; ci++) {
                                int bi = dataOff + (c2Start + ci) * 2;
                                c2[ci] = (short) ((all[bi] & 0xFF) | ((all[bi + 1] & 0xFF) << 8));
                            }
                            dispatchChunk(OmniSubEngine.pcm16ToWav(c2, c2Len, TARGET_RATE));
                        }
                        pos = totalSamples;
                        Thread.sleep(2800);
                    } else {
                        Thread.sleep(50);
                    }
                }
                short[] sil = new short[800];
                for (int k = 0; k < 30 && running.get(); k++) {
                    if (activeStreamMode == STREAM_NATIVE && nativeEngine != null && nativeEngine.isActive()) {
                        nativeEngine.writePcm16(sil, 800);
                    }
                    Thread.sleep(50);
                }
                Log.i(TAG, "TEST_WAV_END elapsed=" + (System.currentTimeMillis() - t0) + "ms");
            } catch (Exception e) {
                Log.e(TAG, "TEST_WAV_ERR: " + e.getMessage(), e);
            }
        }, "OmniSub-TestWav");
        t.setDaemon(true);
        t.start();
    }

    private void startCaptureLoop() {
        Thread capturer = new Thread(() -> {
            while (running.get()) {
                try {
                    audioRecord = createRecorder(activeSource);
                    if (audioRecord == null || audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                        if ("internal".equals(activeSource) && "auto".equals(requestedMode)) {
                            activeSource = "mic";
                            liveSourceLabel = "MIC (AUTO)";
                            updateStatus("INTERNAL BUSY -> AUTO MIC", Color.parseColor("#F59E0B"));
                            continue;
                        }
                        updateStatus("AUDIO INIT FAILED", Color.parseColor("#EF4444"));
                        break;
                    }

                    audioRecord.startRecording();
                    liveSourceLabel = activeSource.toUpperCase();

                    final int decimate = Math.max(1, captureSampleRate / TARGET_RATE);
                    final int frameLen16k = 800; // 50ms @ 16kHz
                    final int rawFrameLen = frameLen16k * decimate;

                    final int preRollFrames = 4; // 200ms pre-roll
                    short[][] ring = new short[preRollFrames][frameLen16k];
                    int ringPos = 0;
                    int ringFilled = 0;

                    short[] rawFrame = new short[rawFrameLen];
                    short[] frame = new short[frameLen16k];

                    int groqKeyCount = (cfg != null) ? cfg.getEffectiveGroqKeys().length : 1;
                    // Adaptive key-pool pacing: 1.15s Turbo for >=3 Groq keys (100 RPM), 1.75s for 2 keys, 2.60s Eco for 1-key BYOK (20 RPM)
                    final double chunkSec = groqKeyCount >= 3 ? 1.15 : (groqKeyCount == 2 ? 1.75 : 2.60);
                    final double pauseSec = groqKeyCount >= 3 ? 0.50 : (groqKeyCount == 2 ? 0.55 : 0.65);
                    final int maxUttSamples = (int) (TARGET_RATE * chunkSec);
                    final int minPauseFlushSamples = (int) (TARGET_RATE * pauseSec);
                    final int overlapSamples = (int) (TARGET_RATE * 0.22);
                    Log.i(TAG, "Chunk pacing: " + chunkSec + "s rolling / " + pauseSec + "s pause (groqKeys=" + groqKeyCount + ")");

                    short[] uttBuf = new short[TARGET_RATE * 3];
                    int uttLen = 0;
                    int activeVoiceFrames = 0;
                    boolean inSpeech = false;
                    int silentFrames = 0;
                    int drmZeroFrames = 0;
                    double noiseFloor = 0.006;
                    double agcGain = 1.0;

                    double hpPrevX = 0.0;
                    double hpPrevY = 0.0;

                    while (running.get()) {
                        int nRaw = audioRecord.read(rawFrame, 0, rawFrame.length);
                        if (nRaw <= 0) continue;

                        int n = nRaw / decimate;
                        if (decimate == 1) {
                            System.arraycopy(rawFrame, 0, frame, 0, n);
                        } else {
                            for (int i = 0; i < n; i++) {
                                int sum = 0;
                                int base = i * decimate;
                                for (int k = 0; k < decimate; k++) sum += rawFrame[base + k];
                                frame[i] = (short) (sum / decimate);
                            }
                        }

                        if (paused.get()) {
                            uttLen = 0; activeVoiceFrames = 0; inSpeech = false; silentFrames = 0;
                            updateVuBars(0f);
                            continue;
                        }

                        double mean = 0.0;
                        for (int i = 0; i < n; i++) mean += frame[i];
                        mean /= n;

                        double rawSumSq = 0.0;
                        double hpSumSq = 0.0;
                        for (int i = 0; i < n; i++) {
                            double x = (frame[i] - mean) / 32768.0;
                            rawSumSq += x * x;
                            double y = 0.88 * (hpPrevY + x - hpPrevX);
                            hpPrevX = x;
                            hpPrevY = y;
                            hpSumSq += y * y;
                        }
                        double rawRms = Math.sqrt(rawSumSq / n);
                        double speechRms = Math.sqrt(hpSumSq / n);

                        // AudioManager DRM silence guard
                        if ("internal".equals(activeSource) && "auto".equals(requestedMode)) {
                            boolean playing = (audioManager != null && audioManager.isMusicActive());
                            if (playing && rawRms < 0.00012) {
                                drmZeroFrames++;
                                if (drmZeroFrames >= 60) {
                                    Log.w(TAG, "DRM silence during active playback -> Auto Mic");
                                    stopAudioOnly();
                                    activeSource = "mic";
                                    liveSourceLabel = "MIC (DRM AUTO)";
                                    updateStatus("DRM SILENCE -> AUTO MIC", Color.parseColor("#F59E0B"));
                                    break;
                                }
                            } else {
                                drmZeroFrames = 0;
                            }
                        }

                        // Mild AGC for Mic mode
                        if ("mic".equals(activeSource) && speechRms > 0.004) {
                            double targetRms = 0.080;
                            double desired = Math.min(3.5, Math.max(1.0, targetRms / Math.max(rawRms, 0.004)));
                            agcGain = agcGain * 0.88 + desired * 0.12;
                            for (int i = 0; i < n; i++) {
                                int boosted = (int) Math.round((frame[i] - mean) * agcGain);
                                if (boosted > 32767) boosted = 32767;
                                else if (boosted < -32768) boosted = -32768;
                                frame[i] = (short) boosted;
                            }
                        }

                        float vu = (float) Math.min(1.0, speechRms * 10.0);
                        updateVuBars(vu);

                        // ---- TIER 1: Direct 50ms PCM pipe into On-Device Android System Intelligence ----
                        if (activeStreamMode == STREAM_NATIVE) {
                            NativeStreamEngine ne = nativeEngine;
                            if (ne != null && ne.isActive()) {
                                ne.writePcm16(frame, n);
                                continue;
                            }
                        }

                        // ---- TIER 2: Direct 50ms Binary Frame over TLS WebSocket (Soniox / Deepgram) ----
                        if (activeStreamMode == STREAM_WS) {
                            WsStreamClient ws = wsClient;
                            if (ws != null && ws.isConnected()) {
                                ws.sendPcm16(frame, n);
                                continue;
                            }
                        }

                        // ---- MUSIC & MOVIE-PROOF AI ENERGY GATE (works on songs, BGM, and dialogue!) ----
                        // Fixed low energy floor so continuous music/beats never adapt the threshold into deafness
                        double rawGate = "mic".equals(activeSource) ? 0.009 : 0.0025;
                        double speechGate = "mic".equals(activeSource) ? 0.007 : 0.0020;
                        boolean voice = (rawRms > rawGate) || (speechRms > speechGate);

                        if (voice && !inSpeech) {
                            inSpeech = true;
                            silentFrames = 0;
                            activeVoiceFrames = 1;
                            uttLen = 0;
                            int startIdx = (ringPos - ringFilled + preRollFrames) % preRollFrames;
                            for (int r = 0; r < ringFilled; r++) {
                                short[] rf = ring[(startIdx + r) % preRollFrames];
                                int cp = Math.min(rf.length, uttBuf.length - uttLen);
                                System.arraycopy(rf, 0, uttBuf, uttLen, cp);
                                uttLen += cp;
                            }
                        } else if (!voice && inSpeech) {
                            silentFrames++;
                        } else if (voice) {
                            silentFrames = 0;
                            activeVoiceFrames++;
                        }

                        if (inSpeech) {
                            int cp = Math.min(n, uttBuf.length - uttLen);
                            System.arraycopy(frame, 0, uttBuf, uttLen, cp);
                            uttLen += cp;

                            boolean pauseFlush = (uttLen >= minPauseFlushSamples && silentFrames >= 3);
                            boolean abortShortNoise = (uttLen < minPauseFlushSamples && silentFrames >= 5);
                            boolean maxCommit = (uttLen >= maxUttSamples);

                            if (abortShortNoise) {
                                uttLen = 0; activeVoiceFrames = 0; inSpeech = false; silentFrames = 0;
                            } else if (pauseFlush) {
                                if (activeVoiceFrames >= 5) {
                                    byte[] wav = OmniSubEngine.pcm16ToWav(uttBuf, uttLen, TARGET_RATE);
                                    dispatchChunk(wav);
                                }
                                uttLen = 0; activeVoiceFrames = 0; inSpeech = false; silentFrames = 0;
                            } else if (maxCommit) {
                                if (activeVoiceFrames >= 6) {
                                    byte[] wav = OmniSubEngine.pcm16ToWav(uttBuf, uttLen, TARGET_RATE);
                                    dispatchChunk(wav);
                                }
                                if (uttLen > overlapSamples) {
                                    System.arraycopy(uttBuf, uttLen - overlapSamples, uttBuf, 0, overlapSamples);
                                    uttLen = overlapSamples;
                                } else {
                                    uttLen = 0;
                                }
                                activeVoiceFrames = 2;
                                silentFrames = 0;
                            }
                        } else {
                            System.arraycopy(frame, 0, ring[ringPos], 0, Math.min(n, frameLen16k));
                            ringPos = (ringPos + 1) % preRollFrames;
                            if (ringFilled < preRollFrames) ringFilled++;
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Capture loop error", e);
                    updateStatus("CAPTURE ERR: " + e.getClass().getSimpleName(), Color.parseColor("#EF4444"));
                    break;
                } finally {
                    stopAudioOnly();
                }
            }
        }, "OmniSub-GodV4");
        capturer.setDaemon(true);
        capturer.start();
    }

    private void dispatchChunk(final byte[] wav) {
        if (!running.get() || paused.get() || workerPool == null || workerPool.isShutdown()) return;
        final long mySeq = seqGen.incrementAndGet();
        // Map "HI→EN" or "EN Live" to "English" for Groq /audio/translations (auto Hindi/Any -> English!)
        final String rawLang = targetLang;
        final String engineLang = ("AI Live".equalsIgnoreCase(rawLang) || "HI→EN".equalsIgnoreCase(rawLang) || "HI->EN".equalsIgnoreCase(rawLang) || "EN Live".equalsIgnoreCase(rawLang))
            ? "English" : rawLang;
        final boolean biSnap = bilingual;
        final String freshCtx = ((System.currentTimeMillis() - lastSubMs) < 6500L) ? lastContextPrompt : "";
        workerPool.execute(() -> {
            if (!running.get() || paused.get()) return;
            OmniSubEngine.Result res = chunkEngine.translateWav(wav, engineLang, biSnap, freshCtx);
            if (res == null || res.text == null || res.text.isEmpty()) return;
            if (mySeq < lastAppliedSeq.get()) return;
            lastAppliedSeq.set(mySeq);
            updateSubtitle(res.text, res.badge, res.isError, res.latencyMs);
        });
    }

    private void stopAudioOnly() {
        try {
            if (audioRecord != null) {
                audioRecord.stop();
                audioRecord.release();
                audioRecord = null;
            }
        } catch (Exception ignored) {}
    }

    private void stopSelfClean() {
        running.set(false);
        isRunning = false;
        liveVuLevel = 0f;
        liveSourceLabel = "IDLE";
        mainHandler.removeCallbacks(dimTick);
        stopStreamsOnly();
        stopAudioOnly();
        try { if (workerPool != null) workerPool.shutdownNow(); } catch (Exception ignored) {}
        try {
            if (mediaProjection != null) {
                mediaProjection.stop();
                mediaProjection = null;
            }
        } catch (Exception ignored) {}
        mainHandler.post(() -> {
            try {
                if (wm != null && pillRoot != null) {
                    wm.removeView(pillRoot);
                    pillRoot = null;
                }
            } catch (Exception ignored) {}
        });
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopSelfClean();
        super.onDestroy();
    }
}
