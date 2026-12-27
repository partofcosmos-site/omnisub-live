# OmniSub Live (Android)

Real-time floating live subtitle and translation overlay for Android (songs, movies, Hindi/Hinglish → English, and multilingual audio).

## Features
- **Built-In AI Pipeline**: Groq Whisper Large v3 / Turbo (`verbose_json` anti-hallucination gate) + Google Gemini 3.1 Flash-Lite automatic failover.
- **Music & Movie-Proof Capture**: Native 48 kHz → 16 kHz Internal Audio (`AudioPlaybackCapture`) + Mic/Speaker with fixed low vocal energy floor (works on songs, heavy BGM, and dialogue) + `AudioManager.isMusicActive()` DRM silence auto-fallback.
- **Real-Time WebSocket Streaming**: Zero-dependency RFC-6455 TLS WebSocket client for Soniox (`stt-rt-v6` real-time one-way `hi/any → en`) and Deepgram Nova-3.
- **Public BYOK Edition**: Zero hardcoded secrets (`IS_PUBLIC = true`). Configure your own Groq, Gemini, Soniox, Deepgram, OpenAI, or Custom OpenAI-compatible API keys in the **API Keys** tab, with JSON import/export, live key verification, HMAC-SHA256 phone device verification, Cinema Pass-Through Lock, and `.SRT` transcript export.

## Building Public Edition (Zero Secrets)
Create `src/com/dualplane/omnisub/BuildKeys.java`:
```java
package com.dualplane.omnisub;
public final class BuildKeys {
    public static final boolean IS_PUBLIC = true;
    public static final String[] GROQ_KEYS = new String[] {};
    public static final String[] GEMINI_KEYS = new String[] {};
}
```
Then compile with Android SDK Build-Tools 35 (`aapt2`, `javac --release 11`, `d8`, `zipalign`, `apksigner`).
