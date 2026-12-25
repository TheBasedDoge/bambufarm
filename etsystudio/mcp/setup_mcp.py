"""Sets up the Thumbnail Generator MCP server on this PC. Started by install_mcp.bat; safe to run again.

1. Makes a private Python environment in %LOCALAPPDATA%\\EtsyStudioMCP\\venv, so nothing your other
   MCP servers use is changed (this server needs version 2 of the "mcp" package).
2. Makes a test thumbnail through the server, using Edge.
3. Adds "thumbnail-generator" to Claude Desktop's config, after saving a backup beside it. It replaces this
   server's old entry, "etsystudio"; other entries are kept.
"""
import json
import os
import shutil
import subprocess
import sys
import venv
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
SERVER = HERE / "etsystudio_mcp.py"
LOCAL = Path(os.environ.get("LOCALAPPDATA") or Path.home() / ".local" / "share")
ROAMING = Path(os.environ.get("APPDATA") or Path.home() / ".config")
VENV = LOCAL / "EtsyStudioMCP" / "venv"
PY = VENV / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
NAME = "claude_desktop_config.json"


def step(n, text):
    print(f"\n[{n}/3] {text}", flush=True)


def stop(text):
    print(f"\nSTOPPED: {text}\nClaude's config was not changed.")
    sys.exit(1)


def config_files():
    """Claude Desktop's config: the normal location, and the one Windows uses for the Store-style install."""
    found = [ROAMING / "Claude" / NAME]
    packages = LOCAL / "Packages"
    if packages.is_dir():
        found += [d / "LocalCache" / "Roaming" / "Claude" / NAME for d in packages.glob("Claude_*")
                  if (d / "LocalCache" / "Roaming" / "Claude").is_dir()]
    existing = [f for f in found if f.is_file()]
    return existing or found[:1]


def add_to_config(path):
    text = path.read_text(encoding="utf-8-sig") if path.is_file() else ""
    try:
        cfg = json.loads(text) if text.strip() else {}
        servers = cfg.setdefault("mcpServers", {})
        servers.pop("etsystudio", None)   # this server's name before it was renamed
        servers["thumbnail-generator"] = {"command": str(PY), "args": [str(SERVER)]}
    except Exception as e:
        print(f"  ! Left {path} alone because it couldn't be read ({e}).")
        return False
    if text:
        backup = path.with_name(f"claude_desktop_config.backup-{datetime.now():%Y%m%d-%H%M%S}.json")
        shutil.copy2(path, backup)
        print(f"  Backup: {backup}")
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), encoding="utf-8")
    os.replace(temp, path)
    print(f"  Added to: {path}\n  Servers now listed: {', '.join(servers)}")
    return True


def main():
    print("Thumbnail Generator MCP setup")
    if sys.version_info < (3, 10):
        stop(f"Python 3.10 or newer is needed; this is {sys.version.split()[0]}. Get it from python.org.")

    step(1, "Installing packages into a private environment (a minute or two the first time)...")
    try:
        if not PY.is_file():
            venv.create(VENV, with_pip=True, clear=VENV.exists())
        subprocess.run([str(PY), "-m", "pip", "install", "--quiet", "--disable-pip-version-check",
                        "-r", str(HERE / "requirements.txt")], check=True)
    except Exception as e:
        stop(f"the packages couldn't be installed ({e}). Check the internet connection and run this again.")
    print("  Done.")

    step(2, "Making test thumbnails with Edge...")
    if subprocess.run([str(PY), str(HERE / "test_mcp.py"), "--no-cutout"]).returncode:
        stop("the test above failed. Copy this window's text to Claude to get it fixed.")

    step(3, "Adding it to Claude Desktop...")
    if not all([add_to_config(f) for f in config_files()]):
        print("\nNot finished: see the note above.")
        sys.exit(1)
    print("\nAll set. Quit Claude completely (right-click its icon near the clock, then Quit) and open it again.\n"
          "Then ask Claude: \"list my thumbnail presets\".")


main()
