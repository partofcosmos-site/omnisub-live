package com.dualplane.omnisub;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * OmniSub Live v4.0.0 GOD-TIER Control Console (4-Tab Obsidian UI):
 * - Tab 0: Live (On-Device ~120ms EN Live, HI->EN, Smart Auto / Internal / Mic, Live VU Meter)
 * - Tab 1: API Keys (Soniox 79ms WS, Deepgram Nova-3 WS, Groq, Gemini, OpenAI, Custom + JSON Import/Export)
 * - Tab 2: Account & Verify (Built-in Login + Phone 6-Digit OTP Verification + HMAC Device Trust)
 * - Tab 3: History (Live timestamped transcript viewer + Copy Text / Copy .SRT)
 */
public class MainActivity extends Activity {
    private static final int REQ_PROJECTION = 1001;
    private static final int REQ_PERMS = 1002;
    private static final String OTP_CHANNEL_ID = "omnisub_verify_ch";

    private ConfigStore cfg;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private int activeTab = 0;

    private Button[] tabBtns;
    private LinearLayout[] tabPanels;
    private TextView badgeEdition;
    private TextView badgeVerify;

    // Live tab widgets
    private TextView statusBanner;
    private View vuFill;
    private TextView vuLabel;
    private Button btnAuto, btnInternal, btnMic;
    private Button[] langBtns;
    private Button btnBilingual;
    private final String[] langs = new String[] { "AI Live", "EN Turbo", "HIâ†’EN", "Original", "Hindi", "Bengali" };

    // API Keys tab widgets
    private TextView keysSummary;
    private Button[] provBtns;
    private final String[] provIds = new String[] { "auto", "groq", "gemini", "soniox", "deepgram", "ondevice" };
    private final String[] provLabels = new String[] { "Auto AI", "Groq AI", "Gemini AI", "Soniox WS", "Deepgram", "On-Device" };
    private EditText edSoniox, edDeepgram, edGroq, edGemini, edOpenAi, edCustomUrl, edCustomKey, edCustomModel;
    private Button btnGroqV3, btnGroqTurbo;
    private TextView keyTestOutput;

    // Account tab widgets
    private TextView acctStatusCard;
    private EditText edEmail, edName, edServerUrl, edAuthToken, edOtpCode;
    private TextView verifyLog;

    // History tab widgets
    private TextView transcriptView;

    private final Runnable liveMeterTick = new Runnable() {
        @Override public void run() {
            if (vuFill != null && vuLabel != null) {
                float lv = OmniSubService.isRunning ? OmniSubService.liveVuLevel : 0f;
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) vuFill.getLayoutParams();
                lp.weight = Math.max(0.02f, Math.min(1f, lv));
                vuFill.setLayoutParams(lp);
                vuLabel.setText(OmniSubService.isRunning
                    ? ("AUDIO LEVEL Â· " + OmniSubService.liveSourceLabel + " Â· " + Math.round(lv * 100) + "%")
                    : "AUDIO LEVEL Â· IDLE");
                if (statusBanner != null && OmniSubService.isRunning && !OmniSubService.liveLastSub.isEmpty()) {
                    statusBanner.setText("LIVE (" + OmniSubService.liveSourceLabel + "): " + OmniSubService.liveLastSub.replace("\n", " "));
                    statusBanner.setTextColor(Color.parseColor("#10B981"));
                }
            }
            uiHandler.postDelayed(this, 160);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        cfg = new ConfigStore(this);
        buildUi();
        requestMissingPerms();
        uiHandler.post(liveMeterTick);

        if (getIntent() != null && getIntent().getStringExtra("test_wav") != null) {
            Intent svc = new Intent(this, OmniSubService.class)
                .setAction(OmniSubService.ACTION_START)
                .putExtra(OmniSubService.EXTRA_MODE, "mic")
                .putExtra(OmniSubService.EXTRA_LANG, "AI Live")
                .putExtra("test_wav", getIntent().getStringExtra("test_wav"));
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } else if (getIntent() != null && getIntent().getBooleanExtra("auto_start", false)) {
            beginLiveSubtitles();
        }
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(liveMeterTick);
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable rounded(String fillHex, String strokeHex, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor(fillHex));
        g.setCornerRadius(dp(radiusDp));
        if (strokeHex != null) g.setStroke(dp(1), Color.parseColor(strokeHex));
        return g;
    }

    private void buildUi() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(Color.parseColor("#0B0D12"));

        // Top Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(18), dp(40), dp(18), dp(10));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("OmniSub Live");
        title.setTextColor(Color.parseColor("#F8FAFC"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        badgeEdition = makeTag(BuildKeys.IS_PUBLIC ? "PUBLIC v5.2" : "PERSONAL AI v5.2",
            BuildKeys.IS_PUBLIC ? "#1E293B" : "#172554",
            BuildKeys.IS_PUBLIC ? "#38BDF8" : "#60A5FA");
        titleRow.addView(badgeEdition);

        badgeVerify = makeTag(cfg.isDeviceVerified() ? "âœ“ VERIFIED" : "UNVERIFIED",
            cfg.isDeviceVerified() ? "#064E3B" : "#27272A",
            cfg.isDeviceVerified() ? "#34D399" : "#A1A1AA");
        LinearLayout.LayoutParams bvLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        bvLp.leftMargin = dp(6);
        titleRow.addView(badgeVerify, bvLp);

        header.addView(titleRow);

        // 4-Tab Segmented Bar
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabBar.setBackground(rounded("#131722", "#1E2433", 12));
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        tbLp.topMargin = dp(12);
        String[] tabNames = new String[] { "Live", "API Keys", "Account", "History" };
        tabBtns = new Button[4];
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setText(tabNames[i]);
            b.setAllCaps(false);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setPadding(dp(4), dp(6), dp(4), dp(6));
            b.setOnClickListener(v -> switchTab(idx));
            tabBar.addView(b, new LinearLayout.LayoutParams(0, dp(36), 1f));
            tabBtns[i] = b;
        }
        header.addView(tabBar, tbLp);
        outer.addView(header);

        // Scrollable Tab Content
        ScrollView scroll = new ScrollView(this);
        LinearLayout contentHost = new LinearLayout(this);
        contentHost.setOrientation(LinearLayout.VERTICAL);
        contentHost.setPadding(dp(18), dp(6), dp(18), dp(36));

        tabPanels = new LinearLayout[4];
        tabPanels[0] = buildLiveTab();
        tabPanels[1] = buildKeysTab();
        tabPanels[2] = buildAccountTab();
        tabPanels[3] = buildHistoryTab();

        for (LinearLayout p : tabPanels) contentHost.addView(p);
        scroll.addView(contentHost);
        outer.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(outer);
        refreshAllUi();
        switchTab(0);
    }

    private LinearLayout buildLiveTab() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);

        statusBanner = new TextView(this);
        String readyDesc = !BuildKeys.IS_PUBLIC
            ? ("âœ“ BUILT-IN AI READY Â· " + cfg.getEffectiveGroqKeys().length + " Groq + " + cfg.getEffectiveGeminiKeys().length + " Gemini Keys Active")
            : ("PUBLIC BYOK Â· " + cfg.totalKeyCount() + " API key(s) configured");
        statusBanner.setText(OmniSubService.isRunning ? "LIVE Â· Floating pill active" : readyDesc);
        statusBanner.setTextColor(Color.parseColor(OmniSubService.isRunning ? "#10B981" : "#38BDF8"));
        statusBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusBanner.setPadding(dp(14), dp(12), dp(14), dp(12));
        statusBanner.setBackground(rounded("#141824", "#242B3D", 12));
        p.addView(statusBanner);

        // Live VU Audio Meter Card
        LinearLayout vuCard = new LinearLayout(this);
        vuCard.setOrientation(LinearLayout.VERTICAL);
        vuCard.setPadding(dp(14), dp(10), dp(14), dp(12));
        vuCard.setBackground(rounded("#121621", "#1E2433", 12));
        LinearLayout.LayoutParams vcl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        vcl.topMargin = dp(10);

        vuLabel = new TextView(this);
        vuLabel.setText("AUDIO LEVEL Â· IDLE");
        vuLabel.setTextColor(Color.parseColor("#64748B"));
        vuLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        vuLabel.setTypeface(Typeface.DEFAULT_BOLD);
        vuCard.addView(vuLabel);

        LinearLayout vuTrack = new LinearLayout(this);
        vuTrack.setOrientation(LinearLayout.HORIZONTAL);
        vuTrack.setBackground(rounded("#0B0E16", null, 6));
        vuTrack.setWeightSum(1f);
        LinearLayout.LayoutParams vtl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8));
        vtl.topMargin = dp(6);
        vuFill = new View(this);
        vuFill.setBackground(rounded("#38BDF8", null, 6));
        vuTrack.addView(vuFill, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.02f));
        vuCard.addView(vuTrack, vtl);
        p.addView(vuCard, vcl);

        // Audio Source (Smart Auto / Internal / Mic)
        addSectionLabel(p, "Audio Capture Engine");
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        btnAuto = makeChoiceButton("Smart Auto", () -> { cfg.setMode("auto"); refreshAllUi(); });
        btnInternal = makeChoiceButton("Internal", () -> { cfg.setMode("internal"); refreshAllUi(); });
        btnMic = makeChoiceButton("Mic / Speaker", () -> { cfg.setMode("mic"); refreshAllUi(); });
        LinearLayout.LayoutParams m1 = new LinearLayout.LayoutParams(0, dp(44), 1f); m1.rightMargin = dp(6);
        LinearLayout.LayoutParams m2 = new LinearLayout.LayoutParams(0, dp(44), 1f); m2.rightMargin = dp(6);
        modeRow.addView(btnAuto, m1);
        modeRow.addView(btnInternal, m2);
        modeRow.addView(btnMic, new LinearLayout.LayoutParams(0, dp(44), 1f));
        p.addView(modeRow);

        TextView modeHint = new TextView(this);
        modeHint.setText("AI Live uses Built-In Groq Whisper Large v3 + Gemini 3.1 AI â€” works on songs, lyrics, movies with heavy music, and automatic Hindiâ†’English.");
        modeHint.setTextColor(Color.parseColor("#64748B"));
        modeHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        modeHint.setPadding(0, dp(6), 0, 0);
        p.addView(modeHint);

        // Target Language (2 rows of 3)
        addSectionLabel(p, "Streaming Mode & Language");
        langBtns = new Button[langs.length];
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (r > 0) rlp.topMargin = dp(6);
            for (int c = 0; c < 3; c++) {
                int i = r * 3 + c;
                final String lg = langs[i];
                langBtns[i] = makeChoiceButton(lg, () -> { cfg.setLang(lg); refreshAllUi(); });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
                if (c < 2) lp.rightMargin = dp(6);
                row.addView(langBtns[i], lp);
            }
            p.addView(row, rlp);
        }

        // Bilingual toggle
        btnBilingual = makeChoiceButton("Bilingual Mode: OFF (Single Language)", () -> {
            cfg.setBilingual(!cfg.isBilingual());
            refreshAllUi();
        });
        LinearLayout.LayoutParams biLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        biLp.topMargin = dp(12);
        p.addView(btnBilingual, biLp);

        // Start / Stop Buttons
        Button startBtn = makePrimaryButton("Start Live Subtitles", "#2563EB", v -> beginLiveSubtitles());
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        sLp.topMargin = dp(18);
        p.addView(startBtn, sLp);

        Button stopBtn = makeSecondaryButton("Stop Floating Pill", v -> {
            startService(new Intent(this, OmniSubService.class).setAction(OmniSubService.ACTION_STOP));
            statusBanner.setText("STOPPED Â· Ready anytime");
            statusBanner.setTextColor(Color.parseColor("#94A3B8"));
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        stLp.topMargin = dp(8);
        p.addView(stopBtn, stLp);

        return p;
    }

    private LinearLayout buildKeysTab() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);

        keysSummary = new TextView(this);
        keysSummary.setTextColor(Color.parseColor("#93C5FD"));
        keysSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        keysSummary.setPadding(dp(12), dp(10), dp(12), dp(10));
        keysSummary.setBackground(rounded("#141926", "#23304C", 10));
        p.addView(keysSummary);

        if (!BuildKeys.IS_PUBLIC) {
            TextView builtInCard = new TextView(this);
            builtInCard.setText(cfg.getBuiltInKeysSummary());
            builtInCard.setTextColor(Color.parseColor("#6EE7B7"));
            builtInCard.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            builtInCard.setTypeface(Typeface.MONOSPACE);
            builtInCard.setPadding(dp(12), dp(10), dp(12), dp(10));
            builtInCard.setBackground(rounded("#064E3B", "#10B981", 10));
            LinearLayout.LayoutParams bilp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            bilp.topMargin = dp(8);
            p.addView(builtInCard, bilp);
        }

        addSectionLabel(p, "Preferred Streaming Engine");
        provBtns = new Button[provIds.length];
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (r > 0) rlp.topMargin = dp(6);
            for (int c = 0; c < 3; c++) {
                int i = r * 3 + c;
                final String pid = provIds[i];
                provBtns[i] = makeChoiceButton(provLabels[i], () -> { cfg.setPreferredProvider(pid); refreshAllUi(); });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
                if (c < 2) lp.rightMargin = dp(6);
                row.addView(provBtns[i], lp);
            }
            p.addView(row, rlp);
        }

        addSectionLabel(p, "Soniox API Key (79ms Real-Time HIâ†’EN WebSocket Â· India Edge)");
        edSoniox = makeInput("Soniox Key... (best for instant Hindiâ†’English movie translation)", false);
        edSoniox.setText(cfg.getSonioxKey());
        p.addView(edSoniox);

        addSectionLabel(p, "Deepgram API Key (Nova-3 WebSocket Â· $200 Free Credit)");
        edDeepgram = makeInput("Deepgram Token... (~150ms word-by-word streaming)", false);
        edDeepgram.setText(cfg.getDeepgramKey());
        p.addView(edDeepgram);

        addSectionLabel(p, "Groq API Keys (1 per line Â· HIâ†’EN Cloud Fallback)");
        edGroq = makeInput("gsk_... (paste 1 or more keys)", true);
        edGroq.setText(cfg.getRawGroqKeys());
        p.addView(edGroq);

        LinearLayout gmRow = new LinearLayout(this);
        gmRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams gmLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        gmLp.topMargin = dp(6);
        btnGroqV3 = makeChoiceButton("whisper-large-v3", () -> { cfg.setGroqModel("whisper-large-v3"); refreshAllUi(); });
        btnGroqTurbo = makeChoiceButton("whisper-large-v3-turbo", () -> { cfg.setGroqModel("whisper-large-v3-turbo"); refreshAllUi(); });
        LinearLayout.LayoutParams g1 = new LinearLayout.LayoutParams(0, dp(36), 1f); g1.rightMargin = dp(6);
        gmRow.addView(btnGroqV3, g1);
        gmRow.addView(btnGroqTurbo, new LinearLayout.LayoutParams(0, dp(36), 1f));
        p.addView(gmRow, gmLp);

        addSectionLabel(p, "Google Gemini API Keys (1 per line Â· Bengali/Bilingual)");
        edGemini = makeInput("AIzaSy... (used for Bengali/Hindi/Bilingual + failover)", true);
        edGemini.setText(cfg.getRawGeminiKeys());
        p.addView(edGemini);

        addSectionLabel(p, "OpenAI API Key (Optional)");
        edOpenAi = makeInput("sk-...", false);
        edOpenAi.setText(cfg.getOpenAiKey());
        p.addView(edOpenAi);

        addSectionLabel(p, "Custom OpenAI-Compatible Endpoint (Local Whisper / OmniRoute)");
        edCustomUrl = makeInput("https://your-host/v1  or  http://localhost:8080/v1", false);
        edCustomUrl.setText(cfg.getCustomBaseUrl());
        p.addView(edCustomUrl);

        edCustomKey = makeInput("Optional Bearer API Key", false);
        edCustomKey.setText(cfg.getCustomApiKey());
        LinearLayout.LayoutParams ckLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ckLp.topMargin = dp(6);
        p.addView(edCustomKey, ckLp);

        edCustomModel = makeInput("Model ID (default: whisper-1)", false);
        edCustomModel.setText(cfg.getCustomModel());
        LinearLayout.LayoutParams cmLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cmLp.topMargin = dp(6);
        p.addView(edCustomModel, cmLp);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = dp(14);
        Button btnSave = makePrimaryButton("Save Keys", "#2563EB", v -> saveKeysFromInputs());
        Button btnTest = makePrimaryButton("Test & Verify", "#059669", v -> runLiveKeyTests());
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(44), 1f); b1.rightMargin = dp(6);
        actionRow.addView(btnSave, b1);
        actionRow.addView(btnTest, new LinearLayout.LayoutParams(0, dp(44), 1f));
        p.addView(actionRow, arLp);

        LinearLayout ioRow = new LinearLayout(this);
        ioRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ioLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ioLp.topMargin = dp(8);
        Button btnExp = makeSecondaryButton("Export JSON", v -> {
            saveKeysFromInputs();
            copyToClipboard("OmniSub Config", cfg.exportConfigJson());
            toast("Config JSON copied to clipboard");
        });
        Button btnImp = makeSecondaryButton("Import Clipboard", v -> {
            String clip = readClipboard();
            if (cfg.importConfigJson(clip)) {
                reloadInputsFromStore();
                refreshAllUi();
                toast("Imported config JSON successfully");
            } else {
                toast("Clipboard does not contain valid OmniSub JSON");
            }
        });
        LinearLayout.LayoutParams i1 = new LinearLayout.LayoutParams(0, dp(40), 1f); i1.rightMargin = dp(6);
        ioRow.addView(btnExp, i1);
        ioRow.addView(btnImp, new LinearLayout.LayoutParams(0, dp(40), 1f));
        p.addView(ioRow, ioLp);

        keyTestOutput = new TextView(this);
        keyTestOutput.setText("Tap 'Test & Verify' to live-probe configured API keys.");
        keyTestOutput.setTextColor(Color.parseColor("#94A3B8"));
        keyTestOutput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        keyTestOutput.setTypeface(Typeface.MONOSPACE);
        keyTestOutput.setPadding(dp(12), dp(10), dp(12), dp(10));
        keyTestOutput.setBackground(rounded("#10131C", "#1E2433", 10));
        LinearLayout.LayoutParams ktLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ktLp.topMargin = dp(10);
        p.addView(keyTestOutput, ktLp);

        return p;
    }

    private LinearLayout buildAccountTab() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);

        acctStatusCard = new TextView(this);
        acctStatusCard.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        acctStatusCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        acctStatusCard.setBackground(rounded("#141824", "#263047", 12));
        p.addView(acctStatusCard);

        addSectionLabel(p, "Built-In Account / Bring Your Own Identity");
        edEmail = makeInput("Email (e.g. you@example.com)", false);
        edEmail.setText(cfg.getAccountEmail());
        p.addView(edEmail);

        edName = makeInput("Display Name", false);
        edName.setText(cfg.getAccountName());
        LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nLp.topMargin = dp(6);
        p.addView(edName, nLp);

        addSectionLabel(p, "Optional Cloud / Hub Auth Server (API Login)");
        edServerUrl = makeInput("https://your-server.example.com  (optional)", false);
        edServerUrl.setText(cfg.getAuthServerUrl());
        p.addView(edServerUrl);

        edAuthToken = makeInput("Account / Hub API Token (optional)", false);
        edAuthToken.setText(cfg.getAuthApiToken());
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = dp(6);
        p.addView(edAuthToken, tLp);

        addSectionLabel(p, "Phone / Device Verification (6-Digit Code)");
        Button btnSendOtp = makePrimaryButton("Send 6-Digit Verification Code to Phone", "#2563EB", v -> {
            cfg.setAccountEmail(edEmail.getText().toString());
            cfg.setAccountName(edName.getText().toString());
            cfg.setAuthServerUrl(edServerUrl.getText().toString());
            cfg.setAuthApiToken(edAuthToken.getText().toString());
            String otp = cfg.generatePhoneOtp();
            dispatchPhoneOtpNotification(otp);
            verifyLog.setText("Verification code sent to this phone's notification shade.\nDevice ID: " + cfg.getDeviceFingerprint() + "\nEnter the 6-digit code below within 5 minutes.");
            verifyLog.setTextColor(Color.parseColor("#38BDF8"));
            toast("6-digit verification notification sent!");
        });
        p.addView(btnSendOtp, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));

        LinearLayout otpRow = new LinearLayout(this);
        otpRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams oLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        oLp.topMargin = dp(8);
        edOtpCode = makeInput("6-digit code", false);
        edOtpCode.setInputType(InputType.TYPE_CLASS_NUMBER);
        Button btnVerifyOtp = makePrimaryButton("Verify Device", "#059669", v -> verifyOtpAndServer());
        LinearLayout.LayoutParams oiLp = new LinearLayout.LayoutParams(0, dp(46), 1f); oiLp.rightMargin = dp(8);
        otpRow.addView(edOtpCode, oiLp);
        otpRow.addView(btnVerifyOtp, new LinearLayout.LayoutParams(0, dp(46), 1f));
        p.addView(otpRow, oLp);

        verifyLog = new TextView(this);
        verifyLog.setText("Device Fingerprint: " + cfg.getDeviceFingerprint() + "\nVerify on this phone to bind an HMAC-SHA256 trust token.");
        verifyLog.setTextColor(Color.parseColor("#94A3B8"));
        verifyLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        verifyLog.setTypeface(Typeface.MONOSPACE);
        verifyLog.setPadding(dp(12), dp(10), dp(12), dp(10));
        verifyLog.setBackground(rounded("#10131C", "#1E2433", 10));
        LinearLayout.LayoutParams vlLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        vlLp.topMargin = dp(10);
        p.addView(verifyLog, vlLp);

        Button btnWipe = makeSecondaryButton("Sign Out & Wipe All Local Keys / Data", v -> {
            cfg.signOutAndWipeAll();
            reloadInputsFromStore();
            refreshAllUi();
            verifyLog.setText("All local keys, account credentials, and trust tokens wiped.");
            toast("Signed out & wiped local data");
        });
        btnWipe.setTextColor(Color.parseColor("#FDA4AF"));
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        wLp.topMargin = dp(16);
        p.addView(btnWipe, wLp);

        return p;
    }

    private LinearLayout buildHistoryTab() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button bRef = makeSecondaryButton("Refresh", v -> refreshHistoryView());
        Button bTxt = makeSecondaryButton("Copy Text", v -> {
            String t = cfg.getTranscriptPlainText();
            if (t.isEmpty()) toast("No transcript yet");
            else { copyToClipboard("OmniSub Transcript", t); toast("Transcript copied"); }
        });
        Button bSrt = makeSecondaryButton("Copy .SRT", v -> {
            String s = cfg.getTranscriptSrt();
            if (s.isEmpty()) toast("No transcript yet");
            else { copyToClipboard("OmniSub SRT", s); toast(".SRT subtitles copied"); }
        });
        Button bClr = makeSecondaryButton("Clear", v -> {
            cfg.clearTranscript();
            refreshHistoryView();
            toast("Transcript cleared");
        });
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, dp(38), 1f); l1.rightMargin = dp(5);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(0, dp(38), 1f); l2.rightMargin = dp(5);
        LinearLayout.LayoutParams l3 = new LinearLayout.LayoutParams(0, dp(38), 1f); l3.rightMargin = dp(5);
        btnRow.addView(bRef, l1); btnRow.addView(bTxt, l2); btnRow.addView(bSrt, l3);
        btnRow.addView(bClr, new LinearLayout.LayoutParams(0, dp(38), 1f));
        p.addView(btnRow);

        transcriptView = new TextView(this);
        transcriptView.setTextColor(Color.parseColor("#E2E8F0"));
        transcriptView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        transcriptView.setTypeface(Typeface.MONOSPACE);
        transcriptView.setPadding(dp(12), dp(12), dp(12), dp(12));
        transcriptView.setBackground(rounded("#10131C", "#1E2433", 10));
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tvLp.topMargin = dp(10);
        p.addView(transcriptView, tvLp);
        refreshHistoryView();
        return p;
    }

    private void switchTab(int idx) {
        activeTab = idx;
        for (int i = 0; i < 4; i++) {
            tabPanels[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
            tabBtns[i].setBackground(rounded(i == idx ? "#2563EB" : "#00000000", null, 9));
            tabBtns[i].setTextColor(Color.parseColor(i == idx ? "#FFFFFF" : "#94A3B8"));
        }
        if (idx == 3) refreshHistoryView();
    }

    private void saveKeysFromInputs() {
        cfg.setSonioxKey(edSoniox.getText().toString());
        cfg.setDeepgramKey(edDeepgram.getText().toString());
        cfg.setRawGroqKeys(edGroq.getText().toString());
        cfg.setRawGeminiKeys(edGemini.getText().toString());
        cfg.setOpenAiKey(edOpenAi.getText().toString());
        cfg.setCustomBaseUrl(edCustomUrl.getText().toString());
        cfg.setCustomApiKey(edCustomKey.getText().toString());
        cfg.setCustomModel(edCustomModel.getText().toString());
        refreshAllUi();
        toast("Saved! " + cfg.totalKeyCount() + " cloud key(s) + On-Device Live active.");
    }

    private void reloadInputsFromStore() {
        if (edSoniox != null) edSoniox.setText(cfg.getSonioxKey());
        if (edDeepgram != null) edDeepgram.setText(cfg.getDeepgramKey());
        if (edGroq != null) edGroq.setText(cfg.getRawGroqKeys());
        if (edGemini != null) edGemini.setText(cfg.getRawGeminiKeys());
        if (edOpenAi != null) edOpenAi.setText(cfg.getOpenAiKey());
        if (edCustomUrl != null) edCustomUrl.setText(cfg.getCustomBaseUrl());
        if (edCustomKey != null) edCustomKey.setText(cfg.getCustomApiKey());
        if (edCustomModel != null) edCustomModel.setText(cfg.getCustomModel());
        if (edEmail != null) edEmail.setText(cfg.getAccountEmail());
        if (edName != null) edName.setText(cfg.getAccountName());
        if (edServerUrl != null) edServerUrl.setText(cfg.getAuthServerUrl());
        if (edAuthToken != null) edAuthToken.setText(cfg.getAuthApiToken());
    }

    private void runLiveKeyTests() {
        saveKeysFromInputs();
        keyTestOutput.setText("Probing configured streaming & cloud providers liveâ€¦");
        keyTestOutput.setTextColor(Color.parseColor("#38BDF8"));
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            sb.append("On-Device Live: ").append(NativeStreamEngine.isSupported() ? "OK (Android 13+ AiAi Pipe Ready)" : "Requires Android 13+").append("\n");
            if (!cfg.getSonioxKey().isEmpty()) sb.append("Soniox WS: Key saved (79ms stt-rt-v6 ready)\n");
            if (!cfg.getDeepgramKey().isEmpty()) sb.append("Deepgram: ").append(OmniSubEngine.probeDeepgramKey(cfg.getDeepgramKey())).append("\n");
            String[] gks = cfg.getEffectiveGroqKeys();
            if (gks.length > 0) sb.append("Groq (").append(gks.length).append("): ").append(OmniSubEngine.probeGroqKey(gks[0])).append("\n");
            String[] mks = cfg.getEffectiveGeminiKeys();
            if (mks.length > 0) sb.append("Gemini (").append(mks.length).append("): ").append(OmniSubEngine.probeGeminiKey(mks[0])).append("\n");
            if (!cfg.getOpenAiKey().isEmpty()) sb.append("OpenAI: ").append(OmniSubEngine.probeOpenAiKey(cfg.getOpenAiKey())).append("\n");
            if (!cfg.getCustomBaseUrl().isEmpty()) sb.append("Custom: ").append(OmniSubEngine.probeCustomEndpoint(cfg.getCustomBaseUrl(), cfg.getCustomApiKey())).append("\n");
            final String out = sb.toString().trim();
            uiHandler.post(() -> {
                keyTestOutput.setText(out);
                keyTestOutput.setTextColor(Color.parseColor(out.contains("OK (") ? "#34D399" : "#FBBF24"));
            });
        }).start();
    }

    private void dispatchPhoneOtpNotification(String otp) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(OTP_CHANNEL_ID, "OmniSub Phone Verification", NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, OTP_CHANNEL_ID)
            : new Notification.Builder(this);
        Notification n = b.setContentTitle("OmniSub Verification Code: " + otp)
            .setContentText("Enter " + otp + " in OmniSub Live to verify device " + cfg.getDeviceFingerprint())
            .setSmallIcon(R.drawable.ic_stat_omnisub)
            .setAutoCancel(true)
            .build();
        nm.notify(18822, n);
    }

    private void verifyOtpAndServer() {
        String code = edOtpCode.getText().toString().trim();
        if (!cfg.verifyPhoneOtp(code)) {
            verifyLog.setText("Invalid or expired 6-digit code. Tap 'Send 6-Digit Verification Code' again.");
            verifyLog.setTextColor(Color.parseColor("#F87171"));
            return;
        }
        refreshAllUi();
        String srv = cfg.getAuthServerUrl();
        if (srv.isEmpty()) {
            verifyLog.setText("âœ“ DEVICE VERIFIED ON PHONE\nAccount: " + cfg.getAccountEmail()
                + "\nDevice ID: " + cfg.getDeviceFingerprint()
                + "\nTrust Token: HMAC-SHA256 bound (" + cfg.getVerifiedAt() + ")");
            verifyLog.setTextColor(Color.parseColor("#34D399"));
            toast("Device verified!");
        } else {
            verifyLog.setText("Phone OTP verified! Contacting auth serverâ€¦");
            new Thread(() -> {
                String res = OmniSubEngine.verifyRemoteAccount(srv, cfg.getAccountEmail(), cfg.getAuthApiToken(), cfg.getDeviceFingerprint());
                uiHandler.post(() -> {
                    verifyLog.setText("âœ“ DEVICE VERIFIED ON PHONE\nServer Check: " + res
                        + "\nDevice ID: " + cfg.getDeviceFingerprint());
                    verifyLog.setTextColor(Color.parseColor("#34D399"));
                });
            }).start();
        }
    }

    private void refreshHistoryView() {
        if (transcriptView == null) return;
        String txt = cfg.getTranscriptPlainText();
        transcriptView.setText(txt.isEmpty() ? "No subtitles captured yet.\nStart live subtitles on the Live tab â€” every line is logged here automatically for .SRT export." : txt);
    }

    private void refreshAllUi() {
        String mode = cfg.getMode();
        styleChoice(btnAuto, "auto".equals(mode));
        styleChoice(btnInternal, "internal".equals(mode));
        styleChoice(btnMic, "mic".equals(mode));

        String lg = cfg.getLang();
        for (int i = 0; i < langs.length; i++) styleChoice(langBtns[i], langs[i].equals(lg));

        boolean bi = cfg.isBilingual();
        btnBilingual.setText(bi ? "Bilingual Mode: ON (Original + " + lg + ")" : "Bilingual Mode: OFF (Single Language)");
        styleChoice(btnBilingual, bi);

        String prov = cfg.getPreferredProvider();
        for (int i = 0; i < provIds.length; i++) styleChoice(provBtns[i], provIds[i].equals(prov));

        styleChoice(btnGroqV3, "whisper-large-v3".equals(cfg.getGroqModel()));
        styleChoice(btnGroqTurbo, "whisper-large-v3-turbo".equals(cfg.getGroqModel()));

        int gCount = cfg.getEffectiveGroqKeys().length;
        int mCount = cfg.getEffectiveGeminiKeys().length;
        keysSummary.setText((BuildKeys.IS_PUBLIC ? "Public Edition (BYOK) Â· " : "God Edition (On-Device + BYOK) Â· ")
            + "On-Device=" + (NativeStreamEngine.isSupported() ? "READY" : "OFF")
            + (cfg.getSonioxKey().isEmpty() ? "" : ", Soniox=1")
            + (cfg.getDeepgramKey().isEmpty() ? "" : ", Deepgram=1")
            + ", Groq=" + gCount + ", Gemini=" + mCount);

        boolean ver = cfg.isDeviceVerified();
        badgeVerify.setText(ver ? "âœ“ VERIFIED" : "UNVERIFIED");
        badgeVerify.setBackground(rounded(ver ? "#064E3B" : "#27272A", null, 8));
        badgeVerify.setTextColor(Color.parseColor(ver ? "#34D399" : "#A1A1AA"));

        acctStatusCard.setText(
            (ver ? "âœ“ VERIFIED DEVICE\n" : "â—‹ NOT YET VERIFIED\n")
            + "Account: " + (cfg.getAccountEmail().isEmpty() ? "Guest / Local BYOK" : cfg.getAccountEmail()) + "\n"
            + "Device ID: " + cfg.getDeviceFingerprint() + " (" + Build.MODEL + ")"
            + (ver ? ("\nVerified At: " + cfg.getVerifiedAt()) : "")
        );
        acctStatusCard.setTextColor(Color.parseColor(ver ? "#A7F3D0" : "#CBD5E1"));
    }

    private TextView makeTag(String text, String bgHex, String fgHex) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(fgHex));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(8), dp(4), dp(8), dp(4));
        tv.setBackground(rounded(bgHex, null, 8));
        return tv;
    }

    private void addSectionLabel(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#CBD5E1"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(14), 0, dp(6));
        parent.addView(tv);
    }

    private EditText makeInput(String hint, boolean multiline) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#475569"));
        et.setTextColor(Color.parseColor("#F8FAFC"));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setBackground(rounded("#131722", "#263047", 10));
        if (multiline) {
            et.setSingleLine(false);
            et.setMinLines(2);
            et.setMaxLines(4);
            et.setGravity(Gravity.TOP | Gravity.START);
        } else {
            et.setSingleLine(true);
        }
        return et;
    }

    private Button makeChoiceButton(String label, Runnable onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(4), dp(2), dp(4), dp(2));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private Button makePrimaryButton(String label, String bgHex, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(rounded(bgHex, null, 12));
        b.setOnClickListener(onClick);
        return b;
    }

    private Button makeSecondaryButton(String label, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor("#CBD5E1"));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        b.setBackground(rounded("#141824", "#283146", 10));
        b.setOnClickListener(onClick);
        return b;
    }

    private void styleChoice(Button b, boolean active) {
        b.setBackground(rounded(active ? "#1E3A8A" : "#141824", active ? "#3B82F6" : "#242B3D", 10));
        b.setTextColor(Color.parseColor(active ? "#FFFFFF" : "#94A3B8"));
    }

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label, text));
    }

    private String readClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence cs = cm.getPrimaryClip().getItemAt(0).getText();
            return cs == null ? "" : cs.toString();
        }
        return "";
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void requestMissingPerms() {
        if (Build.VERSION.SDK_INT >= 23) {
            java.util.ArrayList<String> need = new java.util.ArrayList<>();
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.RECORD_AUDIO);
            }
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.POST_NOTIFICATIONS);
            }
            if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMS);
        }
    }

    private void beginLiveSubtitles() {
        if (!cfg.hasAnyConfiguredEngine()) {
            statusBanner.setText("Add at least 1 API key in the API Keys tab first!");
            statusBanner.setTextColor(Color.parseColor("#F59E0B"));
            switchTab(1);
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            statusBanner.setText("Enable 'Appear on top' for OmniSub Live, then tap Start again");
            statusBanner.setTextColor(Color.parseColor("#F59E0B"));
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            return;
        }
        String mode = cfg.getMode();
        if ("mic".equals(mode)) {
            Intent svc = new Intent(this, OmniSubService.class)
                .setAction(OmniSubService.ACTION_START)
                .putExtra(OmniSubService.EXTRA_MODE, "mic")
                .putExtra(OmniSubService.EXTRA_LANG, cfg.getLang())
                .putExtra(OmniSubService.EXTRA_BILINGUAL, cfg.isBilingual());
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
            statusBanner.setText("LIVE Â· Mic mode active (" + cfg.getLang() + ")");
            statusBanner.setTextColor(Color.parseColor("#10B981"));
            moveTaskToBack(true);
        } else {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                Intent svc = new Intent(this, OmniSubService.class)
                    .setAction(OmniSubService.ACTION_START)
                    .putExtra(OmniSubService.EXTRA_MODE, cfg.getMode())
                    .putExtra(OmniSubService.EXTRA_LANG, cfg.getLang())
                    .putExtra(OmniSubService.EXTRA_BILINGUAL, cfg.isBilingual())
                    .putExtra(OmniSubService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(OmniSubService.EXTRA_RESULT_DATA, data);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                statusBanner.setText("LIVE Â· " + cfg.getMode().toUpperCase() + " active (" + cfg.getLang() + ")");
                statusBanner.setTextColor(Color.parseColor("#10B981"));
                moveTaskToBack(true);
            } else if ("auto".equals(cfg.getMode())) {
                Intent svc = new Intent(this, OmniSubService.class)
                    .setAction(OmniSubService.ACTION_START)
                    .putExtra(OmniSubService.EXTRA_MODE, "mic")
                    .putExtra(OmniSubService.EXTRA_LANG, cfg.getLang())
                    .putExtra(OmniSubService.EXTRA_BILINGUAL, cfg.isBilingual());
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                statusBanner.setText("LIVE Â· Smart Auto fell back to Mic (" + cfg.getLang() + ")");
                statusBanner.setTextColor(Color.parseColor("#F59E0B"));
                moveTaskToBack(true);
            } else {
                statusBanner.setText("Internal capture canceled â€” switch to Smart Auto or Mic");
                statusBanner.setTextColor(Color.parseColor("#F59E0B"));
            }
        }
    }
}
