#!/usr/bin/env python3
"""Lightweight Hackatime auto-heartbeat watcher for OmniSub Live."""
import os, sys, time, subprocess

ROOT = os.path.dirname(os.path.abspath(__file__))
CLI = os.path.expandvars(r"%LOCALAPPDATA%\agy\bin\wakatime-cli.exe")
EXT_LANG = {".java": "Java", ".py": "Python", ".xml": "XML", ".md": "Markdown"}

def scan_mtimes():
    out = {}
    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = [d for d in dirnames if d not in (".git", "build", "dist", "__pycache__")]
        for fn in filenames:
            ext = os.path.splitext(fn)[1].lower()
            if ext in EXT_LANG:
                fp = os.path.join(dirpath, fn)
                if os.path.basename(fp) == "BuildKeys.java":
                    continue
                try:
                    out[fp] = os.path.getmtime(fp)
                except OSError:
                    pass
    return out

def emit(fp):
    if not os.path.exists(CLI):
        return
    lang = EXT_LANG.get(os.path.splitext(fp)[1].lower(), "Text")
    subprocess.run([CLI, "--entity", fp, "--project", "omnisub-live", "--language", lang, "--write", "--plugin", "omnisub-watch/1.0"], check=False)

def main():
    last = scan_mtimes()
    print(f"[hackatime_watch] Watching {len(last)} files in {ROOT} -> project=omnisub-live")
    while True:
        time.sleep(5)
        cur = scan_mtimes()
        for fp, mt in cur.items():
            if mt != last.get(fp):
                emit(fp)
                print(f"[hackatime_watch] Heartbeat -> {os.path.relpath(fp, ROOT)}")
        last = cur

if __name__ == "__main__":
    main()
