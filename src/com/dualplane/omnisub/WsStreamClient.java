package com.dualplane.omnisub;

import android.util.Base64;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * OmniSub Live v4.0.0 Zero-Dependency RFC-6455 TLS WebSocket Streaming Client:
 * - Soniox Real-Time WebSocket (wss://stt-rt.soniox.com/transcribe-websocket):
 *     79ms P95 latency, India endpoint, built-in real-time one-way Hindi/Any -> English translation!
 * - Deepgram Nova-3 Real-Time WebSocket (wss://api.deepgram.com/v1/listen):
 *     ~150ms word-by-word interim & final streaming ($200 free non-expiring credit)!
 */
public final class WsStreamClient {
    private static final String TAG = "OmniSub";

    public interface Listener {
        void onSubtitle(String text, boolean isFinal, String badge);
        void onError(String msg);
    }

    private final Listener listener;
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final Object writeLock = new Object();
    private final SecureRandom rng = new SecureRandom();

    private SSLSocket socket;
    private OutputStream out;
    private String provider = "";
    private final StringBuilder sonioxFinalBuf = new StringBuilder();

    public WsStreamClient(Listener listener) {
        this.listener = listener;
    }

    public boolean connectSoniox(String apiKey, boolean translateToEnglish) {
        close();
        provider = "SONIOX WS";
        sonioxFinalBuf.setLength(0);
        try {
            handshake("stt-rt.soniox.com", 443, "/transcribe-websocket", null);
            JSONObject cfg = new JSONObject();
            cfg.put("api_key", apiKey);
            cfg.put("model", "stt-rt-v6");
            cfg.put("audio_format", "pcm_s16le");
            cfg.put("sample_rate", 16000);
            cfg.put("num_channels", 1);
            if (translateToEnglish) {
                cfg.put("translation", new JSONObject()
                    .put("type", "one_way")
                    .put("target_language", "en"));
            }
            sendFrame(0x1, cfg.toString().getBytes(StandardCharsets.UTF_8));
            connected.set(true);
            startReaderThread(true);
            Log.i(TAG, "Soniox Real-Time WebSocket connected (stt-rt-v6, hi/any->en=" + translateToEnglish + ")");
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Soniox WS connect failed: " + e.getMessage());
            close();
            if (listener != null) listener.onError("Soniox WS: " + e.getMessage());
            return false;
        }
    }

    public boolean connectDeepgram(String apiKey, String langCode) {
        close();
        provider = "DEEPGRAM WS";
        try {
            String langParam = (langCode == null || langCode.isEmpty()) ? "multi" : langCode;
            String path = "/v1/listen?model=nova-3&encoding=linear16&sample_rate=16000&channels=1"
                + "&interim_results=true&smart_format=true&endpointing=250&language=" + langParam;
            handshake("api.deepgram.com", 443, path, "Authorization: Token " + apiKey);
            connected.set(true);
            startReaderThread(false);
            Log.i(TAG, "Deepgram Nova-3 WebSocket connected (lang=" + langParam + ")");
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Deepgram WS connect failed: " + e.getMessage());
            close();
            if (listener != null) listener.onError("Deepgram WS: " + e.getMessage());
            return false;
        }
    }

    private void handshake(String host, int port, String path, String extraHeader) throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        socket = (SSLSocket) factory.createSocket(host, port);
        socket.setSoTimeout(30000);
        socket.setTcpNoDelay(true);
        socket.startHandshake();
        out = socket.getOutputStream();

        byte[] nonce = new byte[16];
        rng.nextBytes(nonce);
        String wsKey = Base64.encodeToString(nonce, Base64.NO_WRAP);

        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        if (extraHeader != null && !extraHeader.isEmpty()) {
            req.append(extraHeader).append("\r\n");
        }
        req.append("\r\n");
        out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();

        // Read HTTP 101 Switching Protocols response headers
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        int prev3 = 0, prev2 = 0, prev1 = 0, b;
        while ((b = in.read()) != -1) {
            hdr.write(b);
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') break;
            prev3 = prev2; prev2 = prev1; prev1 = b;
            if (hdr.size() > 8192) throw new IOException("WS header overflow");
        }
        String respHdr = hdr.toString("US-ASCII");
        if (!respHdr.startsWith("HTTP/1.1 101")) {
            String firstLine = respHdr.split("\r\n")[0];
            throw new IOException("WS Upgrade failed: " + firstLine);
        }
    }

    public void sendPcm16(short[] pcm, int len) {
        if (!connected.get() || len <= 0) return;
        byte[] bytes = new byte[len * 2];
        int p = 0;
        for (int i = 0; i < len; i++) {
            short s = pcm[i];
            bytes[p++] = (byte) (s & 0xFF);
            bytes[p++] = (byte) ((s >> 8) & 0xFF);
        }
        try {
            sendFrame(0x2, bytes); // Binary frame
        } catch (IOException e) {
            connected.set(false);
        }
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        synchronized (writeLock) {
            if (out == null) throw new IOException("Socket closed");
            int len = payload.length;
            ByteArrayOutputStream frame = new ByteArrayOutputStream(len + 14);
            frame.write(0x80 | (opcode & 0x0F));
            if (len < 126) {
                frame.write(0x80 | len);
            } else if (len < 65536) {
                frame.write(0x80 | 126);
                frame.write((len >> 8) & 0xFF);
                frame.write(len & 0xFF);
            } else {
                frame.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) frame.write((int) (((long) len >> (8 * i)) & 0xFF));
            }
            byte[] mask = new byte[4];
            rng.nextBytes(mask);
            frame.write(mask);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            frame.write(masked);
            out.write(frame.toByteArray());
            out.flush();
        }
    }

    private void startReaderThread(final boolean isSoniox) {
        Thread reader = new Thread(() -> {
            try {
                BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 16384);
                while (connected.get()) {
                    int b0 = in.read();
                    if (b0 < 0) break;
                    int b1 = in.read();
                    if (b1 < 0) break;
                    int opcode = b0 & 0x0F;
                    boolean masked = (b1 & 0x80) != 0;
                    long plen = b1 & 0x7F;
                    if (plen == 126) {
                        plen = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                    } else if (plen == 127) {
                        plen = 0;
                        for (int i = 0; i < 8; i++) plen = (plen << 8) | (in.read() & 0xFF);
                    }
                    byte[] maskKey = null;
                    if (masked) {
                        maskKey = new byte[4];
                        readFully(in, maskKey);
                    }
                    byte[] payload = new byte[(int) Math.min(plen, 512 * 1024)];
                    readFully(in, payload);
                    if (masked && maskKey != null) {
                        for (int i = 0; i < payload.length; i++) payload[i] ^= maskKey[i & 3];
                    }
                    if (opcode == 0x8) { // Close
                        break;
                    } else if (opcode == 0x9) { // Ping -> Pong
                        sendFrame(0xA, payload);
                    } else if (opcode == 0x1) { // Text JSON
                        String jsonStr = new String(payload, StandardCharsets.UTF_8);
                        if (isSoniox) handleSonioxJson(jsonStr);
                        else handleDeepgramJson(jsonStr);
                    }
                }
            } catch (Exception e) {
                if (connected.get()) Log.w(TAG, provider + " read closed: " + e.getMessage());
            } finally {
                connected.set(false);
            }
        }, "OmniSub-WSReader");
        reader.setDaemon(true);
        reader.start();
    }

    private void handleSonioxJson(String jsonStr) {
        try {
            JSONObject obj = new JSONObject(jsonStr);
            if (obj.has("error_code")) {
                Log.w(TAG, "Soniox err: " + obj.optString("error_message"));
                return;
            }
            JSONArray tokens = obj.optJSONArray("tokens");
            if (tokens == null || tokens.length() == 0) return;

            StringBuilder nonFinal = new StringBuilder();
            boolean gotTranslation = false;
            for (int i = 0; i < tokens.length(); i++) {
                JSONObject tok = tokens.optJSONObject(i);
                if (tok == null) continue;
                String status = tok.optString("translation_status", "");
                // Prefer translated English tokens when translation is active; also accept English original tokens
                if ("translation".equals(status) || "none".equals(status) || status.isEmpty()) {
                    String txt = tok.optString("text", "");
                    if (txt.isEmpty() || "<end>".equals(txt)) continue;
                    boolean isFinal = tok.optBoolean("is_final", false);
                    if ("translation".equals(status)) gotTranslation = true;
                    if (isFinal) {
                        sonioxFinalBuf.append(txt);
                        if (sonioxFinalBuf.length() > 140) {
                            sonioxFinalBuf.delete(0, sonioxFinalBuf.length() - 95);
                        }
                    } else {
                        nonFinal.append(txt);
                    }
                }
            }
            String combined = (sonioxFinalBuf.toString() + nonFinal.toString()).trim();
            if (!combined.isEmpty() && listener != null) {
                if (combined.length() > 92) {
                    int sp = combined.indexOf(' ', combined.length() - 88);
                    combined = sp > 0 ? combined.substring(sp + 1).trim() : combined.substring(combined.length() - 88);
                }
                String clean = OmniSubEngine.cleanText(combined, false);
                if (!clean.isEmpty()) {
                    listener.onSubtitle(clean, nonFinal.length() == 0, gotTranslation ? "SONIOX HI→EN" : "SONIOX LIVE");
                }
            }
        } catch (Exception ignored) {}
    }

    private void handleDeepgramJson(String jsonStr) {
        try {
            JSONObject obj = new JSONObject(jsonStr);
            JSONObject ch = obj.optJSONObject("channel");
            if (ch == null) return;
            JSONArray alts = ch.optJSONArray("alternatives");
            if (alts == null || alts.length() == 0) return;
            String txt = alts.getJSONObject(0).optString("transcript", "").trim();
            boolean isFinal = obj.optBoolean("is_final", false);
            if (!txt.isEmpty() && listener != null) {
                String clean = OmniSubEngine.cleanText(txt, false);
                if (!clean.isEmpty()) {
                    listener.onSubtitle(clean, isFinal, "DEEPGRAM LIVE");
                }
            }
        } catch (Exception ignored) {}
    }

    private static void readFully(InputStream in, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int n = in.read(dst, off, dst.length - off);
            if (n < 0) throw new IOException("EOF");
            off += n;
        }
    }

    public boolean isConnected() {
        return connected.get();
    }

    public void close() {
        connected.set(false);
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        socket = null;
        out = null;
    }
}
