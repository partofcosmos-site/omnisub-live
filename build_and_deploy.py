import os
import re
import glob
import shutil
import zipfile
import subprocess
from pathlib import Path

ROOT = Path(r"C:\Users\white\omnisub-android")
ENV_PATH = Path(r"C:\Users\white\master-hub\.env")
SDK = Path(r"C:\Users\white\AppData\Local\Android\Sdk")
BUILD_TOOLS = SDK / "build-tools" / "35.0.0"
ANDROID_JAR = SDK / "platforms" / "android-35" / "android.jar"
ADB = SDK / "platform-tools" / "adb.exe"

AAPT2 = BUILD_TOOLS / "aapt2.exe"
D8 = BUILD_TOOLS / "d8.bat"
ZIPALIGN = BUILD_TOOLS / "zipalign.exe"
APKSIGNER = BUILD_TOOLS / "apksigner.bat"

KEYSTORE = ROOT / "omnisub-release.jks"
RES_DIR = ROOT / "res"
DIST_DIR = ROOT / "dist"
BUILD_DIR = ROOT / "build"

PERSONAL_APK = DIST_DIR / "OmniSubLive-v5.2.0-personal.apk"
PUBLIC_APK = DIST_DIR / "OmniSubLive-v5.2.0-public.apk"


def run(cmd, check=True):
    print(">>", " ".join(str(c) for c in cmd), flush=True)
    res = subprocess.run(cmd, capture_output=True, text=True, shell=False)
    if res.stdout.strip():
        print(res.stdout.strip(), flush=True)
    if res.stderr.strip():
        print(res.stderr.strip(), flush=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"Command failed ({res.returncode}): {cmd}")
    return res


def parse_env_keys():
    groq = []
    gemini = []
    if not ENV_PATH.exists():
        raise FileNotFoundError(f"Missing {ENV_PATH}")
    text = ENV_PATH.read_text(encoding="utf-8", errors="ignore")
    kv = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        k = k.strip()
        v = v.strip().strip('"').strip("'")
        if v:
            kv[k] = v

    for i in range(1, 20):
        k = f"GROQ_API_KEY_{i}"
        if k in kv and kv[k] not in groq:
            groq.append(kv[k])
    if "GROQ_API_KEY" in kv and kv["GROQ_API_KEY"] not in groq:
        groq.append(kv["GROQ_API_KEY"])

    for i in range(1, 20):
        k = f"GEMINI_API_KEY_{i}"
        if k in kv and kv[k] not in gemini:
            gemini.append(kv[k])
    if "GEMINI_API_KEY" in kv and kv["GEMINI_API_KEY"] not in gemini:
        gemini.append(kv["GEMINI_API_KEY"])

    return groq, gemini


def write_build_keys(groq, gemini, is_public: bool):
    def fmt_arr(arr):
        if not arr:
            return ""
        escaped = [s.replace("\\", "\\\\").replace('"', '\\"') for s in arr]
        return ",\n        ".join(f'"{s}"' for s in escaped)

    code = f"""package com.dualplane.omnisub;

// Auto-generated at build time. Public builds strictly contain ZERO keys.
public final class BuildKeys {{
    public static final boolean IS_PUBLIC = {"true" if is_public else "false"};
    public static final String[] GROQ_KEYS = new String[] {{
        {fmt_arr([] if is_public else groq)}
    }};
    public static final String[] GEMINI_KEYS = new String[] {{
        {fmt_arr([] if is_public else gemini)}
    }};
}}
"""
    target = ROOT / "src" / "com" / "dualplane" / "omnisub" / "BuildKeys.java"
    target.write_text(code, encoding="utf-8")
    print(f"Wrote BuildKeys.java (IS_PUBLIC={is_public}): {0 if is_public else len(groq)} Groq, {0 if is_public else len(gemini)} Gemini", flush=True)


def ensure_keystore():
    if KEYSTORE.exists():
        return
    run([
        "keytool", "-genkeypair", "-v",
        "-keystore", str(KEYSTORE),
        "-alias", "omnisub",
        "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
        "-storepass", "omnisub2026", "-keypass", "omnisub2026",
        "-dname", "CN=OmniSub Live, OU=DualPlane, O=DualPlane, L=Kolkata, ST=WB, C=IN"
    ])


def build_apk(out_apk: Path):
    if BUILD_DIR.exists():
        shutil.rmtree(BUILD_DIR)
    classes_dir = BUILD_DIR / "classes"
    dex_dir = BUILD_DIR / "dex"
    gen_dir = BUILD_DIR / "gen"
    classes_dir.mkdir(parents=True, exist_ok=True)
    dex_dir.mkdir(parents=True, exist_ok=True)
    gen_dir.mkdir(parents=True, exist_ok=True)
    DIST_DIR.mkdir(parents=True, exist_ok=True)

    res_zip = BUILD_DIR / "res.zip"
    unsigned_apk = BUILD_DIR / "unsigned.apk"
    aligned_apk = BUILD_DIR / "aligned.apk"

    run([str(AAPT2), "compile", "--dir", str(RES_DIR), "-o", str(res_zip)])
    run([
        str(AAPT2), "link",
        "-o", str(unsigned_apk),
        "-I", str(ANDROID_JAR),
        "--manifest", str(ROOT / "AndroidManifest.xml"),
        "--java", str(gen_dir),
        str(res_zip)
    ])

    java_files = sorted(glob.glob(str(ROOT / "src" / "com" / "dualplane" / "omnisub" / "*.java")))
    r_files = sorted(glob.glob(str(gen_dir / "**" / "*.java"), recursive=True))
    print(f"Compiling {len(java_files)} app Java + {len(r_files)} R.java files for {out_apk.name}...", flush=True)
    run(["javac", "--release", "11", "-encoding", "UTF-8", "-cp", str(ANDROID_JAR), "-d", str(classes_dir)] + java_files + r_files)

    class_files = sorted(glob.glob(str(classes_dir / "**" / "*.class"), recursive=True))
    d8_jar = D8.parent / "lib" / "d8.jar"
    if d8_jar.exists():
        run(["java", "-XX:+UseSerialGC", "-Xmx256m", "-cp", str(d8_jar), "com.android.tools.r8.D8", "--min-api", "29", "--lib", str(ANDROID_JAR), "--output", str(dex_dir)] + class_files)
    else:
        run(["cmd", "/c", str(D8), "--min-api", "29", "--lib", str(ANDROID_JAR), "--output", str(dex_dir)] + class_files)

    dex_file = dex_dir / "classes.dex"
    if not dex_file.exists():
        raise FileNotFoundError("classes.dex not generated")
    with zipfile.ZipFile(unsigned_apk, "a", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.write(dex_file, "classes.dex")

    run([str(ZIPALIGN), "-f", "-p", "4", str(unsigned_apk), str(aligned_apk)])
    run([
        "cmd", "/c", str(APKSIGNER), "sign",
        "--ks", str(KEYSTORE),
        "--ks-key-alias", "omnisub",
        "--ks-pass", "pass:omnisub2026",
        "--key-pass", "pass:omnisub2026",
        "--out", str(out_apk),
        str(aligned_apk)
    ])
    run(["java", "-XX:+UseSerialGC", "-Xmx192m", "-jar", str(APKSIGNER.parent / "lib" / "apksigner.jar"), "verify", "--print-certs", str(out_apk)])

    badging = run([str(AAPT2), "dump", "badging", str(out_apk)], check=False).stdout
    if "application-icon-" not in badging:
        raise RuntimeError("ICON AUDIT FAILED: No application-icon found in APK badging!")
    print(f"APK READY + ICON VERIFIED: {out_apk} ({out_apk.stat().st_size} bytes)", flush=True)


def audit_public_apk_zero_secrets(apk_path: Path, groq, gemini):
    with zipfile.ZipFile(apk_path, "r") as zf:
        dex_bytes = zf.read("classes.dex")
    for k in groq + gemini:
        if k.encode("utf-8") in dex_bytes:
            raise RuntimeError("SECURITY AUDIT FAILED: Secret key leaked into Public APK!")
    if (
        re.search(rb"gsk_[A-Za-z0-9]{20,}", dex_bytes)
        or re.search(rb"AIzaSy[A-Za-z0-9_\-]{25,}", dex_bytes)
        or re.search(rb"AQ\.[A-Za-z0-9_\-]{25,}", dex_bytes)
    ):
        raise RuntimeError("SECURITY AUDIT FAILED: Real API key pattern found in Public APK!")
    print("PUBLIC APK ZERO-SECRET AUDIT: PASS (0 real Groq/Gemini/AQ keys in classes.dex)", flush=True)


def deploy_fleet(apk_path: Path):
    res = run([str(ADB), "devices", "-l"])
    by_model = {}
    for line in res.stdout.splitlines()[1:]:
        line = line.strip()
        if not line or "device " not in line:
            continue
        m_tid = re.search(r"transport_id:(\d+)", line)
        m_mod = re.search(r"model:(\S+)", line)
        if m_tid:
            serial = line.split()[0]
            model = m_mod.group(1) if m_mod else serial
            # Prefer local 192.168.x.x over Tailscale 100.x.x.x for the same model!
            if model not in by_model or serial.startswith("192.168."):
                by_model[model] = (m_tid.group(1), model, serial)

    devices = list(by_model.values())
    print(f"Deduplicated Android fleet (LAN-preferred): {devices}", flush=True)
    for tid, model, serial in devices:
        print(f"=== Deploying {apk_path.name} to {model} ({serial}, transport_id={tid}, --user 0) ===", flush=True)
        run([str(ADB), "-t", tid, "install", "--user", "0", "-r", "-g", str(apk_path)])
        run([str(ADB), "-t", tid, "shell", "pm", "grant", "--user", "0", "com.dualplane.omnisub", "android.permission.RECORD_AUDIO"], check=False)
        run([str(ADB), "-t", tid, "shell", "pm", "grant", "--user", "0", "com.dualplane.omnisub", "android.permission.POST_NOTIFICATIONS"], check=False)
        run([str(ADB), "-t", tid, "shell", "appops", "set", "--user", "0", "com.dualplane.omnisub", "SYSTEM_ALERT_WINDOW", "allow"], check=False)
        chk = run([str(ADB), "-t", tid, "shell", "dumpsys", "package", "com.dualplane.omnisub"], check=False)
        for ln in chk.stdout.splitlines():
            if "versionCode=" in ln or "versionName=" in ln:
                print(f"  [{model}] {ln.strip()}", flush=True)


if __name__ == "__main__":
    groq, gemini = parse_env_keys()
    ensure_keystore()

    write_build_keys(groq, gemini, is_public=True)
    build_apk(PUBLIC_APK)
    audit_public_apk_zero_secrets(PUBLIC_APK, groq, gemini)

    write_build_keys(groq, gemini, is_public=False)
    build_apk(PERSONAL_APK)
    deploy_fleet(PERSONAL_APK)
    print("ALL_DONE_OK", flush=True)


def send_hackatime_heartbeats():
    cli = os.path.expandvars(r"%LOCALAPPDATA%\agy\bin\wakatime-cli.exe")
    if not os.path.exists(cli):
        return
    targets = [
        (os.path.join(ROOT, "src", "com", "dualplane", "omnisub", "OmniSubService.java"), "Java"),
        (os.path.join(ROOT, "src", "com", "dualplane", "omnisub", "OmniSubEngine.java"), "Java"),
        (os.path.join(ROOT, "src", "com", "dualplane", "omnisub", "MainActivity.java"), "Java"),
        (os.path.join(ROOT, "src", "com", "dualplane", "omnisub", "ConfigStore.java"), "Java"),
        (os.path.join(ROOT, "AndroidManifest.xml"), "XML"),
        (os.path.join(ROOT, "build_and_deploy.py"), "Python"),
    ]
    sent = 0
    for fp, lang in targets:
        if os.path.exists(fp):
            r = subprocess.run([cli, "--entity", fp, "--project", "omnisub-live", "--language", lang, "--write", "--plugin", "omnisub-builder/5.2.0"], capture_output=True)
            if r.returncode == 0:
                sent += 1
    print(f"HACKATIME_BUILD_HEARTBEATS={sent}")
