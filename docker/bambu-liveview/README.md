# Docker files for the farm

On Windows, use the installer instead: see [Docker farm](../../docs/docker-farm.md). It fills in everything below. These steps are for setting it up by hand, for example on Linux.

| File here | Becomes |
|---|---|
| `server - compose.yml` | `compose.yml`. Replace `FARM_TIMEZONE`, for example with `Europe/Berlin` |
| `server - Dockerfile` | `Dockerfile` |
| `reverse-proxy.conf` | `reverse-proxy.conf`. Replace `YOUR_HOSTNAME`, or use `_` for any name |
| `nginx-certificate.sh` | `nginx-certificate.sh` |
| `example - mediamtx.yml` | `mediamtx.yml` |
| `example - mediamtx.env` | `mediamtx.env`. Enter this computer's address in `MTX_WEBRTCADDITIONALHOSTS` |
| `example - printers.list` | `printers.list`, only for X1 and H2 cameras |

1. Copy these into a new folder under their new names, with `build-printers-env.sh` and the app as `bambu-web.jar`.
2. Add a certificate as `cert.pem` and `key.pem`.
3. Make a `data` folder with an empty `https` folder and a `.env` file in it. Start from the [smallest example](../../docs/settings.md#smallest-working-file) and add:

   ```properties
   bambu.use-bouncy-castle=true
   bambu.live-view-url=/_camerastream/
   bambu.mediamtx-rtsp-url=rtsp://mediamtx:8554
   ```
4. For X1 and H2 cameras, list each printer in `printers.list` as `<id> <ip> <access-code>` and run `./build-printers-env.sh`. The id is the one in `.env`, without underscores. Also set `bambu.printers.<id>.stream.live-view=true`. Without such printers, create an empty `printers.env`.
5. Start it with `docker compose up -d` and open `https://<address>:8081`.

Run `build-printers-env.sh` again after a printer's firmware update if its picture is gone: the printer then has a new certificate.

`data/.env`, `data/https`, `key.pem`, `printers.list` and `printers.env` contain secrets. Keep them out of git.

`example - compose.yml` is the older layout, where each part is configured separately.

| Port | For |
|---|---|
| 8081 TCP | The web page, over HTTPS |
| 8189 TCP and UDP | Live video |
