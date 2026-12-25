# Windows installer

`build-installer.sh` makes `BambuFarm-Setup-<version>.exe`: a one-click installer for a PC that has never had the
app, which also upgrades an existing install. It needs no admin rights, Java or Docker on the PC.

    installer/build-installer.sh 2026.12.25 bambu/target/bambu-web-runner.jar <parts> <out dir>

Runs on Linux with Go, a JDK, `makensis` and `unzip`. `FAST=1` skips the slow compression for test builds.
Use a higher version for each release: the data backup before an upgrade is made when the version changes.

`<parts>` holds the third-party pieces, which are not in git:

| Path | Used on 2026-12-25 |
|---|---|
| `jre/` | Temurin 21.0.13.1 for Windows x64, from the `jdk4py` 21.0.13.1 wheel on PyPI (without `include/` and `lib/jvm.lib`) |
| `mediamtx.exe` | mediamtx v1.21.2, built from its Go module with hls.js 1.7.3 from npm |
| `ffmpeg.exe` | FFmpeg 9.0.2, from the `imageio-ffmpeg` 0.8.2 wheel on PyPI |

`licenses/` has their licenses and the exact source for these versions, and goes into the installer. Update it when a piece
changes: `licenses/go-modules.txt` holds the license files of every module that `go version -m` lists in the two programs.

- `launcher/` is `BambuFarm.exe`: tray icon, first-run setup page, and a local address that does what nginx does on
  the full farm. It starts the app and the camera relay, and restarts the app when it exits with code 75.
- `stopper/` lets the launcher shut the app down cleanly on Windows.
- `check-private.sh` runs on every build and stops it when it finds keys, access codes, data files or anything listed
  in `private-words.txt`, a file you make beside it (one pattern per line; git ignores it).
- `fakeprinter/` is a stand-in for an X1C's MQTT port, for testing without a printer.

On the PC, the program goes to `%LOCALAPPDATA%\Programs\BambuFarm` and is replaced by every upgrade. Settings and data
are in `%LOCALAPPDATA%\BambuFarm` and are kept. `data\.env` there holds all settings.
