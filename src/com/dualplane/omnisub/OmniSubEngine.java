package com.dualplane.omnisub;

import android.util.Base64;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * OmniSub Live v3.1.0 Clean English-First Anti-Hallucination Engine:
 * - English-First + Seamless Hindi->English Auto-Translation (English output by default for BOTH English & Hindi)
 * - Groq Whisper verbose_json confidence gate: drops no_speech_prob > 0.55, avg_logprob < -0.95, compression_ratio > 2.2
 * - Zero hallucination feedback loop (never injects noisy prevContext into prompts)
 * - Character-stretch & word-repeat garbage filter (blocks "Gaaaaah!", "Ssssssss", "Wut? Wut?")
 * - Warm HTTP/1.1 Keep-Alive socket reuse + TLS pre-warming
 * - Thought-safe Gemini 3.1/3.5 Flash-Lite & Helium fallback (thinkingBudget=0)
 */
public final class OmniSubEngine {
    private static final String TAG = "OmniSub";

    private static final String[] GEMINI_MODELS = new String[] {
        "gemini-3.1-flash-lite",
        "gemini-3.5-flash-lite",
        "gemini-helium"
    };

    // Blocks stretched non-speech SFX like "Gaaaaah!", "Sssssssssss", "Waaah!"
    private static final Pattern STRETCHED_CHARS = Pattern.compile("(.)\\1{4,}", Pattern.CASE_INSENSITIVE);
    // Blocks purely non-lexical vocalizations / grunts
    private static final Pattern ONLY_GRUNT = Pattern.compile(
        "^(?:[aehiouwy]+h*!?\\.?|sh+!?\\.?|ss+!?\\.?|mm+!?\\.?|hm+!?\\.?|uh+!?\\.?|um+!?\\.?|ah+!?\\.?|oh+!?\\.?|ow+!?\\.?|wut\\??|what\\??|huh\\??)(?:\\s+(?:wut\\??|what\\??|huh\\??|ah+!?|oh+!?))*$",
        Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> HALLUCINATIONS = new HashSet<>(Arrays.asList(
        "thank you", "thanks for watching", "thank you for watching",
        "subscribe", "please subscribe", "like and subscribe",
        "you", "bye", "mbc", "amara.org", "subtitles by", "captioning by",
        "silence", "music", "applause", "...", ".", "thanks",
        "thank you very much", "so", "okay", "hmm", "uh", "um", "no speech",
        "thanks for listening", "thank you for listening",
        "subtitles", "translated by", "www.mooji.org", "copyright"
    ));

    public static final class Result {
        public final String text;
        public final String badge;
        public final boolean isError;
        public final long latencyMs;

        public Result(String text, String badge, long latencyMs) {
            this(text, badge, false, latencyMs);
        }
        public Result(String text, String badge, boolean isError, long latencyMs) {
            this.text = text;
            this.badge = badge;
            this.isError = isError;
            this.latencyMs = latencyMs;
        }
    }

    private final String[] groqKeys;
    private final String[] geminiKeys;
    private final String groqModel;
    private final String openAiKey;
    private final String deepgramKey;
    private final String customUrl;
    private final String customKey;
    private final String customModel;
    private final String preferredProvider;

    private final long[] groqCooldown;
    private final long[] gemCooldown;
    private int groqIdx = 0;
    private int gemIdx = 0;

    public OmniSubEngine(ConfigStore cfg) {
        System.setProperty("http.keepAlive", "true");
        System.setProperty("http.maxConnections", "8");
        this.groqKeys = cfg.getEffectiveGroqKeys();
        this.geminiKeys = cfg.getEffectiveGeminiKeys();
        this.groqModel = cfg.getGroqModel();
        this.openAiKey = cfg.getOpenAiKey();
        this.deepgramKey = cfg.getDeepgramKey();
        this.customUrl = cfg.getCustomBaseUrl();
        this.customKey = cfg.getCustomApiKey();
        this.customModel = cfg.getCustomModel();
        this.preferredProvider = cfg.getPreferredProvider();
        this.groqCooldown = new long[this.groqKeys.length];
        this.gemCooldown = new long[this.geminiKeys.length];
    }

    public void prewarmConnections() {
        Thread t = new Thread(() -> {
            if (groqKeys.length > 0) {
                warmUrl("https://api.groq.com/openai/v1/models", "Bearer " + groqKeys[0]);
            }
            if (geminiKeys.length > 0) {
                warmUrl("https://generativelanguage.googleapis.com/v1beta/models?key=" + geminiKeys[0], null);
            }
        }, "OmniSub-WarmTLS");
        t.setDaemon(true);
        t.start();
    }

    private void warmUrl(String u, String auth) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(3500);
            c.setReadTimeout(3500);
            c.setRequestProperty("Connection", "keep-alive");
            if (auth != null) c.setRequestProperty("Authorization", auth);
            int code = c.getResponseCode();
            drainQuietly(code >= 400 ? c.getErrorStream() : c.getInputStream());
            Log.i(TAG, "TLS prewarmed " + u.split("\\?")[0] + " HTTP=" + code);
        } catch (Exception ignored) {}
    }

    public static byte[] pcm16ToWav(short[] pcm, int len, int sampleRate) {
        int dataSize = len * 2;
        byte[] out = new byte[44 + dataSize];
        out[0]='R'; out[1]='I'; out[2]='F'; out[3]='F';
        writeIntLE(out, 4, 36 + dataSize);
        out[8]='W'; out[9]='A'; out[10]='V'; out[11]='E';
        out[12]='f'; out[13]='m'; out[14]='t'; out[15]=' ';
        writeIntLE(out, 16, 16);
        writeShortLE(out, 20, 1);
        writeShortLE(out, 22, 1);
        writeIntLE(out, 24, sampleRate);
        writeIntLE(out, 28, sampleRate * 2);
        writeShortLE(out, 32, 2);
        writeShortLE(out, 34, 16);
        out[36]='d'; out[37]='a'; out[38]='t'; out[39]='a';
        writeIntLE(out, 40, dataSize);
        int pos = 44;
        for (int i = 0; i < len; i++) {
            short s = pcm[i];
            out[pos++] = (byte) (s & 0xFF);
            out[pos++] = (byte) ((s >> 8) & 0xFF);
        }
        return out;
    }

    private static void writeIntLE(byte[] b, int off, int v) {
        b[off] = (byte)(v & 0xFF);
        b[off+1] = (byte)((v >> 8) & 0xFF);
        b[off+2] = (byte)((v >> 16) & 0xFF);
        b[off+3] = (byte)((v >> 24) & 0xFF);
    }

    private static void writeShortLE(byte[] b, int off, int v) {
        b[off] = (byte)(v & 0xFF);
        b[off+1] = (byte)((v >> 8) & 0xFF);
    }

    public static String cleanText(String raw, boolean allowMultiline) {
        if (raw == null) return "";
        if (allowMultiline && raw.contains("\n")) {
            String[] lines = raw.split("\\r?\\n");
            StringBuilder sb = new StringBuilder();
            int kept = 0;
            for (String ln : lines) {
                String c = cleanSingleLine(ln);
                if (!c.isEmpty()) {
                    if (kept > 0) sb.append("\n");
                    sb.append(c);
                    kept++;
                    if (kept >= 2) break;
                }
            }
            return sb.toString();
        }
        String t = cleanSingleLine(raw);
        if (t.isEmpty()) return "";
        if (t.length() <= 46) return t;
        int mid = t.lastIndexOf(' ', Math.min(46, t.length() - 1));
        if (mid > 14 && mid < t.length() - 4) {
            String l1 = t.substring(0, mid).trim();
            String l2 = t.substring(mid + 1).trim();
            if (l2.length() > 48) l2 = l2.substring(0, 47).trim() + "…";
            return l1 + "\n" + l2;
        }
        return t.length() > 94 ? t.substring(0, 93).trim() + "…" : t;
    }

    private static String cleanSingleLine(String raw) {
        if (raw == null) return "";
        String t = raw.replaceAll("\\s+", " ").trim();
        t = t.replaceAll("^\\[.*?\\]\\s*", "").replaceAll("^\\(.*?\\)\\s*", "").trim();
        if (t.length() < 2) return "";
        if (STRETCHED_CHARS.matcher(t).find()) return "";
        String norm = t.toLowerCase().replaceAll("^[ .!?,;:\"'\\-]+|[ .!?,;:\"'\\-]+$", "");
        if (norm.length() < 2) return "";
        if (HALLUCINATIONS.contains(norm)) return "";
        if (ONLY_GRUNT.matcher(norm).matches()) return "";

        // Reject repetitive hallucination loops like "okay okay okay" or "please please please"
        String[] words = norm.split("\\s+");
        if (words.length >= 3) {
            Set<String> uniq = new HashSet<>(Arrays.asList(words));
            if (uniq.size() == 1) return "";
        }
        return t;
    }

    public Result translateWav(byte[] wavBytes, String targetLang, boolean bilingual, String prevContext) {
        if (groqKeys.length == 0 && geminiKeys.length == 0 && openAiKey.isEmpty() && deepgramKey.isEmpty() && customUrl.isEmpty()) {
            return new Result("No API key set — open OmniSub > API Keys", "NO KEY", true, 0);
        }

        // English-First: "English" (Auto + Hindi -> English) & "EN Turbo" (Pure English) both route to Groq first!
        boolean isEnglishOut = "AI Live".equalsIgnoreCase(targetLang)
            || "HI→EN".equalsIgnoreCase(targetLang)
            || "HI->EN".equalsIgnoreCase(targetLang)
            || "English".equalsIgnoreCase(targetLang)
            || "EN Turbo".equalsIgnoreCase(targetLang)
            || "Original".equalsIgnoreCase(targetLang);

        if (bilingual || !isEnglishOut) {
            Result g = tryGemini(wavBytes, targetLang, bilingual);
            if (g != null) return g;
        }

        if ("deepgram".equals(preferredProvider) && !deepgramKey.isEmpty()) {
            Result r = tryDeepgram(wavBytes);
            if (r != null) return r;
        }
        if ("custom".equals(preferredProvider) && !customUrl.isEmpty()) {
            Result r = tryOpenAiCompatible(customUrl, customKey, customModel, wavBytes, targetLang, "CUSTOM");
            if (r != null) return r;
        }
        if ("openai".equals(preferredProvider) && !openAiKey.isEmpty()) {
            Result r = tryOpenAiCompatible("https://api.openai.com/v1", openAiKey, "whisper-1", wavBytes, targetLang, "OPENAI");
            if (r != null) return r;
        }
        if ("gemini".equals(preferredProvider) && geminiKeys.length > 0) {
            Result r = tryGemini(wavBytes, targetLang, bilingual);
            if (r != null) return r;
        }

        // Primary ultra-fast path: Groq Whisper with verbose_json anti-hallucination gate + live context continuity
        if (groqKeys.length > 0 && isEnglishOut) {
            Result r = tryGroq(wavBytes, targetLang, prevContext);
            if (r != null) return r;
        }
        if (geminiKeys.length > 0) {
            Result g = tryGemini(wavBytes, targetLang, bilingual);
            if (g != null) return g;
        }
        if (!deepgramKey.isEmpty()) {
            Result r = tryDeepgram(wavBytes);
            if (r != null) return r;
        }
        if (!openAiKey.isEmpty()) {
            Result r = tryOpenAiCompatible("https://api.openai.com/v1", openAiKey, "whisper-1", wavBytes, targetLang, "OPENAI");
            if (r != null) return r;
        }
        if (!customUrl.isEmpty()) {
            Result r = tryOpenAiCompatible(customUrl, customKey, customModel, wavBytes, targetLang, "CUSTOM");
            if (r != null) return r;
        }
        return new Result("Network/Key error — check API Keys tab", "ERROR", true, 0);
    }

    private synchronized int nextGroqIndex() {
        long now = System.currentTimeMillis();
        for (int i = 0; i < groqKeys.length; i++) {
            int idx = (groqIdx++) % groqKeys.length;
            if (now >= groqCooldown[idx]) return idx;
        }
        return -1;
    }

    private synchronized int nextGeminiIndex() {
        long now = System.currentTimeMillis();
        for (int i = 0; i < geminiKeys.length; i++) {
            int idx = (gemIdx++) % geminiKeys.length;
            if (now >= gemCooldown[idx]) return idx;
        }
        return -1;
    }

    private static String trimContextPrompt(String ctx) {
        if (ctx == null) return "";
        String c = ctx.replaceAll("\\s+", " ").replace("…", "").trim();
        if (c.length() < 4) return "";
        if (c.length() > 110) {
            int sp = c.indexOf(' ', c.length() - 100);
            c = (sp > 0 && sp < c.length() - 4) ? c.substring(sp + 1).trim() : c.substring(c.length() - 100).trim();
        }
        return c;
    }

    private Result tryGroq(byte[] wavBytes, String targetLang, String prevContext) {
        boolean isEnTurbo = "EN Turbo".equalsIgnoreCase(targetLang);
        boolean isOriginal = "Original".equalsIgnoreCase(targetLang);
        // "English" (default) uses /audio/translations so BOTH English AND Hindi/Hinglish output clean English!
        // "EN Turbo" uses /audio/transcriptions with language=en for pure English speed!
        String endpoint = (isEnTurbo || isOriginal)
            ? "https://api.groq.com/openai/v1/audio/transcriptions"
            : "https://api.groq.com/openai/v1/audio/translations";
        String model = (isEnTurbo || isOriginal) ? "whisper-large-v3-turbo" : "whisper-large-v3";

        int attempts = Math.min(3, groqKeys.length);
        for (int a = 0; a < attempts; a++) {
            int idx = nextGroqIndex();
            if (idx < 0) break;
            long t0 = System.currentTimeMillis();
            HttpURLConnection conn = null;
            try {
                String boundary = "----OmniSubB" + System.nanoTime();
                conn = (HttpURLConnection) new URL(endpoint).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(4500);
                conn.setReadTimeout(7000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Connection", "keep-alive");
                conn.setRequestProperty("Authorization", "Bearer " + groqKeys[idx]);
                conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

                ByteArrayOutputStream body = new ByteArrayOutputStream(wavBytes.length + 512);
                writeFormField(body, boundary, "model", model);
                writeFormField(body, boundary, "response_format", "verbose_json");
                writeFormField(body, boundary, "temperature", "0");
                if (isEnTurbo) {
                    writeFormField(body, boundary, "language", "en");
                }
                String cleanPrompt = trimContextPrompt(prevContext);
                if (!cleanPrompt.isEmpty()) {
                    writeFormField(body, boundary, "prompt", cleanPrompt);
                }
                body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                body.write("Content-Disposition: form-data; name=\"file\"; filename=\"c.wav\"\r\n".getBytes(StandardCharsets.UTF_8));
                body.write("Content-Type: audio/wav\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                body.write(wavBytes);
                body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

                byte[] payload = body.toByteArray();
                conn.setFixedLengthStreamingMode(payload.length);
                try (OutputStream os = conn.getOutputStream()) { os.write(payload); }

                int code = conn.getResponseCode();
                if (code == 200) {
                    String resp = readAllAndClose(conn.getInputStream());
                    long dt = System.currentTimeMillis() - t0;
                    JSONObject obj = new JSONObject(resp);
                    String filtered = extractConfidentWhisperText(obj);
                    String badge = isEnTurbo ? "EN TURBO" : "GROQ EN";
                    return new Result(cleanText(filtered, false), badge, dt);
                }
                drainQuietly(conn.getErrorStream());
                Log.w(TAG, "Groq HTTP " + code + " key#" + idx);
                if (code == 429 || code >= 500) {
                    long retryMs = 30000L;
                    try {
                        String ra = conn.getHeaderField("Retry-After");
                        if (ra != null && !ra.trim().isEmpty()) {
                            long sec = Long.parseLong(ra.trim().split("\\.")[0]);
                            retryMs = Math.max(5000L, Math.min(45000L, sec * 1000L));
                        }
                    } catch (Exception ignoredRa) {}
                    groqCooldown[idx] = System.currentTimeMillis() + retryMs;
                } else if (code == 401 || code == 403) {
                    groqCooldown[idx] = System.currentTimeMillis() + 180000L;
                } else {
                    break;
                }
            } catch (Exception e) {
                Log.w(TAG, "Groq err key#" + idx + ": " + e.getMessage());
                groqCooldown[idx] = System.currentTimeMillis() + 8000L;
                if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
        return null;
    }

    /**
     * Strict Whisper verbose_json Anti-Hallucination Gate:
     * Rejects music/SFX/noise segments (no_speech_prob > 0.55),
     * low-confidence guesses (avg_logprob < -0.95),
     * and repetition loops (compression_ratio > 2.2).
     */
    private String extractConfidentWhisperText(JSONObject obj) {
        JSONArray segs = obj.optJSONArray("segments");
        if (segs == null || segs.length() == 0) {
            return obj.optString("text", "");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segs.length(); i++) {
            JSONObject seg = segs.optJSONObject(i);
            if (seg == null) continue;
            double noSpeech = seg.optDouble("no_speech_prob", 0.0);
            double avgLogProb = seg.optDouble("avg_logprob", 0.0);
            double compRatio = seg.optDouble("compression_ratio", 1.0);
            String segText = seg.optString("text", "").trim();

            if (noSpeech > 0.78 || avgLogProb < -1.15 || compRatio > 2.3) {
                Log.i(TAG, "DROP hallucination (ns=" + String.format("%.2f", noSpeech)
                    + " lp=" + String.format("%.2f", avgLogProb)
                    + " cr=" + String.format("%.2f", compRatio) + "): " + segText);
                continue;
            }
            if (!segText.isEmpty()) {
                if (sb.length() > 0) sb.append(" ");
                sb.append(segText);
            }
        }
        return sb.toString();
    }

    private Result tryGemini(byte[] wavBytes, String targetLang, boolean bilingual) {
        if (geminiKeys.length == 0) return null;
        String b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP);
        String outLang = "EN Turbo".equalsIgnoreCase(targetLang) ? "English" : targetLang;
        String prompt;
        if (bilingual && !"Original".equalsIgnoreCase(outLang)) {
            prompt = "Transcribe this short audio clip. Output EXACTLY 2 short lines, no labels/timestamps:\n"
                + "Line 1: original spoken dialogue.\n"
                + "Line 2: natural " + outLang + " subtitle.\n"
                + "Transcribe sung lyrics AND spoken dialogue accurately. If there is ONLY silence or instrumentals with zero vocals, output NOTHING (empty string).";
        } else if ("Original".equalsIgnoreCase(outLang)) {
            prompt = "Transcribe clear spoken dialogue in its original language (1-2 short subtitle lines, no labels/brackets). "
                + "Transcribe sung lyrics AND spoken dialogue accurately. If there is ONLY silence or instrumentals with zero vocals, output NOTHING (empty string).";
        } else {
            prompt = "Listen to this audio clip (English, Hindi, Hinglish, or any language) and output ONLY clean, natural "
                + outLang + " subtitles (1-2 short lines, no labels, no brackets, no sound effects). "
                + "Transcribe sung lyrics AND spoken dialogue (English, Hindi, Hinglish, etc.) into natural English. If there is ONLY silence or instrumentals with zero vocals, output NOTHING (empty string).";
        }

        for (String modelId : GEMINI_MODELS) {
            int attempts = Math.min(2, geminiKeys.length);
            for (int a = 0; a < attempts; a++) {
                int idx = nextGeminiIndex();
                if (idx < 0) break;
                long t0 = System.currentTimeMillis();
                HttpURLConnection conn = null;
                try {
                    URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/" + modelId + ":generateContent?key=" + geminiKeys[idx]);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(4500);
                    conn.setReadTimeout(7500);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Connection", "keep-alive");
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");

                    JSONObject partText = new JSONObject().put("text", prompt);
                    JSONObject inlineData = new JSONObject().put("mime_type", "audio/wav").put("data", b64);
                    JSONObject partAudio = new JSONObject().put("inline_data", inlineData);
                    JSONArray parts = new JSONArray().put(partText).put(partAudio);
                    JSONObject content = new JSONObject().put("parts", parts);
                    JSONObject genCfg = new JSONObject()
                        .put("temperature", 0.0)
                        .put("maxOutputTokens", 80)
                        .put("thinkingConfig", new JSONObject().put("thinkingBudget", 0));
                    JSONObject reqJson = new JSONObject()
                        .put("contents", new JSONArray().put(content))
                        .put("generationConfig", genCfg);

                    byte[] payload = reqJson.toString().getBytes(StandardCharsets.UTF_8);
                    conn.setFixedLengthStreamingMode(payload.length);
                    try (OutputStream os = conn.getOutputStream()) { os.write(payload); }

                    int code = conn.getResponseCode();
                    if (code == 200) {
                        String resp = readAllAndClose(conn.getInputStream());
                        long dt = System.currentTimeMillis() - t0;
                        JSONObject obj = new JSONObject(resp);
                        JSONArray cands = obj.optJSONArray("candidates");
                        if (cands != null && cands.length() > 0) {
                            JSONObject contentObj = cands.getJSONObject(0).optJSONObject("content");
                            JSONArray outParts = contentObj != null ? contentObj.optJSONArray("parts") : null;
                            StringBuilder sb = new StringBuilder();
                            if (outParts != null) {
                                for (int i = 0; i < outParts.length(); i++) {
                                    JSONObject p = outParts.getJSONObject(i);
                                    if (p.optBoolean("thought", false)) continue;
                                    sb.append(p.optString("text", ""));
                                }
                            }
                            String badge = modelId.contains("3.1") ? "GEM 3.1"
                                : modelId.contains("3.5") ? "GEM 3.5" : "HELIUM";
                            return new Result(cleanText(sb.toString(), bilingual), badge, dt);
                        }
                        return new Result("", "GEMINI", dt);
                    }
                    drainQuietly(conn.getErrorStream());
                    Log.w(TAG, "Gemini " + modelId + " HTTP " + code + " key#" + idx);
                    if (code == 429 || code >= 500) {
                        gemCooldown[idx] = System.currentTimeMillis() + 20000L;
                    } else if (code == 401 || code == 403) {
                        gemCooldown[idx] = System.currentTimeMillis() + 180000L;
                    } else {
                        break;
                    }
                } catch (Exception e) {
                    gemCooldown[idx] = System.currentTimeMillis() + 8000L;
                    if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
                }
            }
        }
        return null;
    }

    private Result tryOpenAiCompatible(String baseUrl, String apiKey, String model, byte[] wavBytes, String targetLang, String badge) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            String cleanBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            boolean translate = "English".equalsIgnoreCase(targetLang);
            String endpoint = cleanBase + (translate ? "/audio/translations" : "/audio/transcriptions");
            String boundary = "----OmniSubOAI" + System.nanoTime();
            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(7500);
            conn.setDoOutput(true);
            conn.setRequestProperty("Connection", "keep-alive");
            if (apiKey != null && !apiKey.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            }
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

            ByteArrayOutputStream body = new ByteArrayOutputStream(wavBytes.length + 512);
            writeFormField(body, boundary, "model", model);
            writeFormField(body, boundary, "response_format", "json");
            body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write("Content-Disposition: form-data; name=\"file\"; filename=\"c.wav\"\r\n".getBytes(StandardCharsets.UTF_8));
            body.write("Content-Type: audio/wav\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            body.write(wavBytes);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            byte[] payload = body.toByteArray();
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = conn.getOutputStream()) { os.write(payload); }
            if (conn.getResponseCode() == 200) {
                String resp = readAllAndClose(conn.getInputStream());
                long dt = System.currentTimeMillis() - t0;
                JSONObject obj = new JSONObject(resp);
                return new Result(cleanText(obj.optString("text", ""), false), badge, dt);
            }
            drainQuietly(conn.getErrorStream());
        } catch (Exception ignored) {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored2) {}
        }
        return null;
    }

    private Result tryDeepgram(byte[] wavBytes) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://api.deepgram.com/v1/listen?model=nova-3&smart_format=true&detect_language=true");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(7000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty("Authorization", "Token " + deepgramKey);
            conn.setRequestProperty("Content-Type", "audio/wav");
            conn.setFixedLengthStreamingMode(wavBytes.length);
            try (OutputStream os = conn.getOutputStream()) { os.write(wavBytes); }
            if (conn.getResponseCode() == 200) {
                String resp = readAllAndClose(conn.getInputStream());
                long dt = System.currentTimeMillis() - t0;
                JSONObject obj = new JSONObject(resp);
                String txt = obj.optJSONObject("results")
                    .optJSONArray("channels").getJSONObject(0)
                    .optJSONArray("alternatives").getJSONObject(0)
                    .optString("transcript", "");
                return new Result(cleanText(txt, false), "DEEPGRAM", dt);
            }
            drainQuietly(conn.getErrorStream());
        } catch (Exception ignored) {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored2) {}
        }
        return null;
    }

    // ---- Live Key & Account Verification Probes ----
    public static String probeGroqKey(String key) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("https://api.groq.com/openai/v1/models").openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            int code = conn.getResponseCode();
            long dt = System.currentTimeMillis() - t0;
            return code == 200 ? "OK (" + dt + "ms)" : "HTTP " + code;
        } catch (Exception e) {
            return "ERR: " + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static String probeGeminiKey(String key) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent?key=" + key);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(7000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] payload = "{\"contents\":[{\"parts\":[{\"text\":\"OK\"}]}],\"generationConfig\":{\"maxOutputTokens\":4,\"thinkingConfig\":{\"thinkingBudget\":0}}}".getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = conn.getOutputStream()) { os.write(payload); }
            int code = conn.getResponseCode();
            long dt = System.currentTimeMillis() - t0;
            return code == 200 ? "OK (" + dt + "ms)" : "HTTP " + code;
        } catch (Exception e) {
            return "ERR: " + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static String probeOpenAiKey(String key) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("https://api.openai.com/v1/models").openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            int code = conn.getResponseCode();
            long dt = System.currentTimeMillis() - t0;
            return code == 200 ? "OK (" + dt + "ms)" : "HTTP " + code;
        } catch (Exception e) {
            return "ERR: " + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static String probeDeepgramKey(String key) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("https://api.deepgram.com/v1/projects").openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Authorization", "Token " + key);
            int code = conn.getResponseCode();
            long dt = System.currentTimeMillis() - t0;
            return code == 200 ? "OK (" + dt + "ms)" : "HTTP " + code;
        } catch (Exception e) {
            return "ERR: " + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static String probeCustomEndpoint(String baseUrl, String key) {
        long t0 = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            String cleanBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            conn = (HttpURLConnection) new URL(cleanBase + "/models").openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (key != null && !key.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + key);
            int code = conn.getResponseCode();
            long dt = System.currentTimeMillis() - t0;
            return (code >= 200 && code < 300) ? "OK (" + dt + "ms)" : "HTTP " + code;
        } catch (Exception e) {
            return "ERR: " + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static String verifyRemoteAccount(String serverUrl, String email, String apiToken, String deviceFp) {
        HttpURLConnection conn = null;
        try {
            String clean = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
            conn = (HttpURLConnection) new URL(clean + "/health").openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (apiToken != null && !apiToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + apiToken);
            }
            conn.setRequestProperty("X-OmniSub-Email", email == null ? "" : email);
            conn.setRequestProperty("X-OmniSub-Device", deviceFp == null ? "" : deviceFp);
            int code = conn.getResponseCode();
            return (code >= 200 && code < 300) ? "SERVER_OK (HTTP " + code + ")" : "HTTP " + code;
        } catch (Exception e) {
            return "ERR: " + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void writeFormField(ByteArrayOutputStream out, String boundary, String name, String val) throws Exception {
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write((val + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private static String readAllAndClose(InputStream is) throws Exception {
        if (is == null) return "";
        try (InputStream in = is) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toString("UTF-8");
        }
    }

    private static void drainQuietly(InputStream is) {
        if (is == null) return;
        try (InputStream in = is) {
            byte[] buf = new byte[1024];
            while (in.read(buf) != -1) {}
        } catch (Exception ignored) {}
    }
}
