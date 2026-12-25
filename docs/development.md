# Building it yourself

| Folder | What it is |
|---|---|
| `bambu/` | The app: Java 21, Quarkus, Vaadin |
| `common/` | Printer messages and file formats |
| `docker/bambu-liveview/` | The Docker farm's files |
| `installer/` | The Windows installer and its launcher |
| `etsystudio/` | The thumbnail maker's tests, agent server and guide |
| `desktop/rainmeter/` | The desktop widget |
| `tools/`, `.githooks/` | The private data check and the upload script |

## Build and test

You need Java 21. Maven comes with the project.

```bash
./mvnw package -Pproduction     # Linux, macOS (mvnw.cmd on Windows)
```

This runs the tests and writes `bambu/target/bambu-web.jar`. To run it, put it in an empty folder with a `.env` file ([smallest example](settings.md#smallest-working-file)) and start it there:

```bash
java -Djdk.tls.useExtendedMasterSecret=false -jar bambu-web.jar
```

X1 and H2 cameras also need `ffmpeg` for the AI checks, and [MediaMTX](https://github.com/bluenviron/mediamtx) for live video. To run it as a Linux service, see [README.service.md](README.service.md).

## Scripts for the Docker farm

| Script | What it does |
|---|---|
| `build.ps1` | Builds and tests. Puts the app and `BUILD.txt` in `dist\` |
| `deploy.ps1` | Builds, tests, copies the app into the farm folder and restarts it |
| `update-live.ps1` | The one-click update: `deploy.ps1` with a backup before and an undo after |
| `install-live.ps1 -MakeKit` | Packs `BambuFarm-Server-<date>.zip` for another computer |
| `heartbeat.ps1` | Restarts a farm that doesn't answer |

Add `-Force` to `build.ps1` or `deploy.ps1` to rebuild the web pages completely. The scripts find the farm folder through `-ProdPath`, then `BAMBUFARM_PROD`, then `prod-path.txt` beside them.

The Windows installer is described in [installer/README.md](../installer/README.md).

## Adding a setting

Add it to `BambuConfig`. It then appears in the app by itself. Give it a name and explanation in `SettingsText`, and add it to [settings.md](settings.md).

## Uploading to GitHub

**Publish to GitHub.cmd** uploads the files of the last commit as one new commit. It never uploads the local history.

Every upload first goes through `tools/private-check.sh`. It looks for keys and tokens, and compares every file with the farm's own values: settings, access codes, certificates, sign-ins, buyers and order numbers. It names the setting and the file, never the value, and stops the upload if it finds anything. If it can't find the farm folder, it refuses.

It can't recognise private things that are in neither the settings nor the data files, such as a photo or an old customer's name.

The same check runs before each commit once you turn it on: `git config core.hooksPath .githooks`. To check a folder, such as an unpacked installer: `tools/private-check.sh --dir <folder>`.
