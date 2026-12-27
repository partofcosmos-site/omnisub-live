package com.dualplane.omnisub;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Centralized persistent config, BYOK API key store (On-Device + Soniox + Deepgram + Groq + Gemini + OpenAI + Custom),
 * Account/Phone Device Verification, and live transcript history for OmniSub Live v4.0.0.
 */
public final class ConfigStore {
    private static final String PREFS = "omnisub_v2_prefs";
    private final SharedPreferences sp;
    private final Context ctx;

    public ConfigStore(Context context) {
        this.ctx = context.getApplicationContext();
        this.sp = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---- Core Playback / UI Settings ----
    public String getMode() { return sp.getString("mode", "auto"); } // "auto", "internal", "mic"
    public void setMode(String v) { sp.edit().putString("mode", v).apply(); }

    public String getLang() {
        String v = sp.getString("lang", "AI Live");
        if (!sp.getBoolean("v5_lang_migrated", false)) {
            sp.edit().putString("lang", "AI Live").putBoolean("v5_lang_migrated", true).apply();
            return "AI Live";
        }
        return v;
    }
    public void setLang(String v) {
        sp.edit().putString("lang", v).putBoolean("v5_lang_migrated", true).apply();
    }

    public String getBuiltInKeysSummary() {
        if (BuildKeys.IS_PUBLIC) return "";
        StringBuilder sb = new StringBuilder();
        int gc = BuildKeys.GROQ_KEYS != null ? BuildKeys.GROQ_KEYS.length : 0;
        int mc = BuildKeys.GEMINI_KEYS != null ? BuildKeys.GEMINI_KEYS.length : 0;
        sb.append("✓ BUILT-IN PERSONAL AI PRE-CONFIGURED\n");
        if (gc > 0) {
            String k0 = BuildKeys.GROQ_KEYS[0];
            String mask = k0.length() > 10 ? (k0.substring(0, 7) + "…" + k0.substring(k0.length() - 4)) : "active";
            sb.append("• Groq Whisper Large v3: ").append(gc).append(" keys active (").append(mask).append(")\n");
        }
        if (mc > 0) {
            String k0 = BuildKeys.GEMINI_KEYS[0];
            String mask = k0.length() > 10 ? (k0.substring(0, 6) + "…" + k0.substring(k0.length() - 4)) : "active";
            sb.append("• Gemini 3.1 Flash-Lite: ").append(mc).append(" keys active (").append(mask).append(")");
        }
        return sb.toString().trim();
    }

    public boolean isBilingual() { return sp.getBoolean("bilingual", false); }
    public void setBilingual(boolean v) { sp.edit().putBoolean("bilingual", v).apply(); }

    public int getFontSizeSp() { return sp.getInt("font_sp", 17); }
    public void setFontSizeSp(int v) { sp.edit().putInt("font_sp", v).apply(); }

    public int getPillYDp() { return sp.getInt("pill_y_dp", 76); }
    public void setPillYDp(int v) { sp.edit().putInt("pill_y_dp", v).apply(); }

    public String getGroqModel() { return sp.getString("groq_model", "whisper-large-v3"); }
    public void setGroqModel(String v) { sp.edit().putString("groq_model", v).apply(); }

    public String getPreferredProvider() { return sp.getString("provider", "auto"); }
    public void setPreferredProvider(String v) { sp.edit().putString("provider", v).apply(); }

    // ---- BYOK API Keys (comma or newline separated for multi-key rotation) ----
    public String getSonioxKey() { return sp.getString("byok_soniox", ""); }
    public void setSonioxKey(String v) { sp.edit().putString("byok_soniox", v == null ? "" : v.trim()).apply(); }

    public String getDeepgramKey() { return sp.getString("byok_deepgram", ""); }
    public void setDeepgramKey(String v) { sp.edit().putString("byok_deepgram", v == null ? "" : v.trim()).apply(); }

    public String getRawGroqKeys() { return sp.getString("byok_groq", ""); }
    public void setRawGroqKeys(String v) { sp.edit().putString("byok_groq", v == null ? "" : v.trim()).apply(); }

    public String getRawGeminiKeys() { return sp.getString("byok_gemini", ""); }
    public void setRawGeminiKeys(String v) { sp.edit().putString("byok_gemini", v == null ? "" : v.trim()).apply(); }

    public String getOpenAiKey() { return sp.getString("byok_openai", ""); }
    public void setOpenAiKey(String v) { sp.edit().putString("byok_openai", v == null ? "" : v.trim()).apply(); }

    public String getCustomBaseUrl() { return sp.getString("byok_custom_url", ""); }
    public void setCustomBaseUrl(String v) { sp.edit().putString("byok_custom_url", v == null ? "" : v.trim()).apply(); }

    public String getCustomApiKey() { return sp.getString("byok_custom_key", ""); }
    public void setCustomApiKey(String v) { sp.edit().putString("byok_custom_key", v == null ? "" : v.trim()).apply(); }

    public String getCustomModel() { return sp.getString("byok_custom_model", "whisper-1"); }
    public void setCustomModel(String v) { sp.edit().putString("byok_custom_model", v == null || v.trim().isEmpty() ? "whisper-1" : v.trim()).apply(); }

    public String[] getEffectiveGroqKeys() {
        List<String> out = splitKeys(getRawGroqKeys());
        if (!BuildKeys.IS_PUBLIC && BuildKeys.GROQ_KEYS != null) {
            for (String k : BuildKeys.GROQ_KEYS) {
                if (k != null && !k.isEmpty() && !out.contains(k)) out.add(k);
            }
        }
        return out.toArray(new String[0]);
    }

    public String[] getEffectiveGeminiKeys() {
        List<String> out = splitKeys(getRawGeminiKeys());
        if (!BuildKeys.IS_PUBLIC && BuildKeys.GEMINI_KEYS != null) {
            for (String k : BuildKeys.GEMINI_KEYS) {
                if (k != null && !k.isEmpty() && !out.contains(k)) out.add(k);
            }
        }
        return out.toArray(new String[0]);
    }

    public boolean hasAnyConfiguredEngine() {
        return NativeStreamEngine.isSupported()
            || !getSonioxKey().isEmpty()
            || !getDeepgramKey().isEmpty()
            || getEffectiveGroqKeys().length > 0
            || getEffectiveGeminiKeys().length > 0
            || !getOpenAiKey().isEmpty()
            || !getCustomBaseUrl().isEmpty();
    }

    public int totalKeyCount() {
        int c = getEffectiveGroqKeys().length + getEffectiveGeminiKeys().length;
        if (!getSonioxKey().isEmpty()) c++;
        if (!getDeepgramKey().isEmpty()) c++;
        if (!getOpenAiKey().isEmpty()) c++;
        if (!getCustomBaseUrl().isEmpty()) c++;
        return c;
    }

    public static List<String> splitKeys(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String[] parts = raw.split("[\\r\\n,;]+");
        for (String p : parts) {
            String t = p.trim();
            if (t.length() >= 8 && !out.contains(t)) out.add(t);
        }
        return out;
    }

    // ---- Built-In Account & Phone/Device Verification ----
    public String getAccountEmail() { return sp.getString("acct_email", ""); }
    public void setAccountEmail(String v) { sp.edit().putString("acct_email", v == null ? "" : v.trim()).apply(); }

    public String getAccountName() { return sp.getString("acct_name", ""); }
    public void setAccountName(String v) { sp.edit().putString("acct_name", v == null ? "" : v.trim()).apply(); }

    public String getAuthServerUrl() { return sp.getString("acct_server", ""); }
    public void setAuthServerUrl(String v) { sp.edit().putString("acct_server", v == null ? "" : v.trim()).apply(); }

    public String getAuthApiToken() { return sp.getString("acct_token", ""); }
    public void setAuthApiToken(String v) { sp.edit().putString("acct_token", v == null ? "" : v.trim()).apply(); }

    public boolean isDeviceVerified() {
        String sig = sp.getString("device_trust_sig", "");
        String email = getAccountEmail();
        if (sig.isEmpty() || email.isEmpty()) return false;
        return sig.equals(computeTrustSignature(email, getDeviceFingerprint()));
    }

    public String getVerifiedAt() { return sp.getString("device_verified_at", ""); }

    public String getDeviceFingerprint() {
        String cached = sp.getString("device_fp", "");
        if (!cached.isEmpty()) return cached;
        String aid = "";
        try {
            aid = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Exception ignored) {}
        String raw = (aid == null ? "unknown" : aid) + "|" + Build.MANUFACTURER + "|" + Build.MODEL + "|" + Build.DEVICE;
        String fp = sha256Hex(raw).substring(0, 16).toUpperCase(Locale.US);
        sp.edit().putString("device_fp", fp).apply();
        return fp;
    }

    public String generatePhoneOtp() {
        SecureRandom sr = new SecureRandom();
        int code = 100000 + sr.nextInt(900000);
        String otp = String.valueOf(code);
        long exp = System.currentTimeMillis() + 5 * 60 * 1000L;
        sp.edit().putString("pending_otp", otp).putLong("pending_otp_exp", exp).apply();
        return otp;
    }

    public boolean verifyPhoneOtp(String enteredCode) {
        String expected = sp.getString("pending_otp", "");
        long exp = sp.getLong("pending_otp_exp", 0L);
        if (expected.isEmpty() || System.currentTimeMillis() > exp) return false;
        if (!expected.equals(enteredCode == null ? "" : enteredCode.trim())) return false;
        markDeviceVerified();
        return true;
    }

    public void markDeviceVerified() {
        String email = getAccountEmail();
        if (email.isEmpty()) email = "device@" + getDeviceFingerprint().toLowerCase(Locale.US);
        String sig = computeTrustSignature(email, getDeviceFingerprint());
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
        sp.edit()
            .putString("acct_email", email)
            .putString("device_trust_sig", sig)
            .putString("device_verified_at", ts)
            .remove("pending_otp")
            .apply();
    }

    public void signOutAndWipeAll() {
        sp.edit().clear().apply();
    }

    private String computeTrustSignature(String email, String fp) {
        try {
            String salt = "OmniSubLiveV2::" + fp;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] h = mac.doFinal((email.toLowerCase(Locale.US) + "|" + fp).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return sha256Hex(email + "|" + fp);
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "0000000000000000";
        }
    }

    // ---- Export / Import Config JSON ----
    public String exportConfigJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("version", "4.0");
            o.put("mode", getMode());
            o.put("lang", getLang());
            o.put("bilingual", isBilingual());
            o.put("groq_model", getGroqModel());
            o.put("soniox_key", getSonioxKey());
            o.put("deepgram_key", getDeepgramKey());
            o.put("groq_keys", getRawGroqKeys());
            o.put("gemini_keys", getRawGeminiKeys());
            o.put("openai_key", getOpenAiKey());
            o.put("custom_url", getCustomBaseUrl());
            o.put("custom_key", getCustomApiKey());
            o.put("custom_model", getCustomModel());
            o.put("account_email", getAccountEmail());
            o.put("account_name", getAccountName());
            o.put("auth_server", getAuthServerUrl());
            return o.toString(2);
        } catch (Exception e) {
            return "{}";
        }
    }

    public boolean importConfigJson(String json) {
        try {
            JSONObject o = new JSONObject(json);
            if (o.has("mode")) setMode(o.optString("mode", "auto"));
            if (o.has("lang")) setLang(o.optString("lang", "EN Live"));
            if (o.has("bilingual")) setBilingual(o.optBoolean("bilingual", false));
            if (o.has("groq_model")) setGroqModel(o.optString("groq_model", "whisper-large-v3"));
            if (o.has("soniox_key")) setSonioxKey(o.optString("soniox_key", ""));
            if (o.has("deepgram_key")) setDeepgramKey(o.optString("deepgram_key", ""));
            if (o.has("groq_keys")) setRawGroqKeys(o.optString("groq_keys", ""));
            if (o.has("gemini_keys")) setRawGeminiKeys(o.optString("gemini_keys", ""));
            if (o.has("openai_key")) setOpenAiKey(o.optString("openai_key", ""));
            if (o.has("custom_url")) setCustomBaseUrl(o.optString("custom_url", ""));
            if (o.has("custom_key")) setCustomApiKey(o.optString("custom_key", ""));
            if (o.has("custom_model")) setCustomModel(o.optString("custom_model", "whisper-1"));
            if (o.has("account_email")) setAccountEmail(o.optString("account_email", ""));
            if (o.has("account_name")) setAccountName(o.optString("account_name", ""));
            if (o.has("auth_server")) setAuthServerUrl(o.optString("auth_server", ""));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---- Live Transcript History (last 120 cues) ----
    public synchronized void appendTranscript(String text, String badge) {
        if (text == null || text.trim().isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(sp.getString("transcript_log", "[]"));
            JSONObject item = new JSONObject();
            item.put("ts", new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()));
            item.put("ms", System.currentTimeMillis());
            item.put("badge", badge == null ? "" : badge);
            item.put("text", text.replace("\n", " "));
            arr.put(item);
            if (arr.length() > 120) {
                JSONArray trimmed = new JSONArray();
                for (int i = arr.length() - 120; i < arr.length(); i++) trimmed.put(arr.get(i));
                arr = trimmed;
            }
            sp.edit().putString("transcript_log", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    public synchronized String getTranscriptPlainText() {
        try {
            JSONArray arr = new JSONArray(sp.getString("transcript_log", "[]"));
            if (arr.length() == 0) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                sb.append("[").append(o.optString("ts")).append("] ");
                String b = o.optString("badge");
                if (!b.isEmpty()) sb.append("(").append(b).append(") ");
                sb.append(o.optString("text")).append("\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "";
        }
    }

    public synchronized String getTranscriptSrt() {
        try {
            JSONArray arr = new JSONArray(sp.getString("transcript_log", "[]"));
            if (arr.length() == 0) return "";
            long baseMs = arr.getJSONObject(0).optLong("ms", System.currentTimeMillis());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                long start = Math.max(0, o.optLong("ms", baseMs) - baseMs);
                long end = (i + 1 < arr.length())
                    ? Math.max(start + 1500, arr.getJSONObject(i + 1).optLong("ms", baseMs) - baseMs)
                    : start + 3500;
                sb.append(i + 1).append("\n")
                  .append(fmtSrtMs(start)).append(" --> ").append(fmtSrtMs(end)).append("\n")
                  .append(o.optString("text")).append("\n\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "";
        }
    }

    public synchronized void clearTranscript() {
        sp.edit().remove("transcript_log").apply();
    }

    private static String fmtSrtMs(long ms) {
        long h = ms / 3600000;
        long m = (ms % 3600000) / 60000;
        long s = (ms % 60000) / 1000;
        long rem = ms % 1000;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, rem);
    }
}
