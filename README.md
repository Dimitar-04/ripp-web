# RIPP web catalogue

## Run on a VPS

Install Docker Engine with the Compose plugin. From the root of this checkout, run:

```sh
docker compose up -d
```

Open `http://YOUR_VPS_IP:7080/`. The first run builds the Java backend and bundles the frontend. Use `docker compose ps` to check startup and `docker compose logs -f web` to view logs. The SQLite tracker registry lives in the `registry` volume and survives container recreation and `docker compose down`. Running `docker compose down -v` deletes the registry.

After pulling changes, run `docker compose up -d --build` to rebuild the image and apply them.

## Configure the deployment

The default setup serves HTTP on port 7080 and accepts tracker registrations. To use your existing tracker immediately, set `RIPP_WEB_TRACKER_URL` in an optional `.env` file beside `compose.yaml`. Use its reachable HTTPS URL or an explicit public IP for HTTP.

| Optional `.env` variable | Default | Purpose |
| --- | --- | --- |
| `RIPP_WEB_TRACKER_URL` | Empty | Use a preferred tracker without waiting for it to register |
| `RIPP_WEB_PUBLISH_HOST` | `0.0.0.0` | Set to `127.0.0.1` when a reverse proxy runs directly on the VPS |
| `RIPP_WEB_PUBLISH_PORT` | `7080` | Change the published host port |

For a public HTTPS site, point your reverse proxy at the published port. To offer the Windows client ZIP, mount the ZIP read-only in a local `compose.override.yaml` and set `RIPP_WEB_WINDOWS_PACKAGE` to its path inside the container.

See the [backend configuration](ripp-web-backend/README.md) for tracker registration details and the [Windows demo setup](docs/RIPP-demo-setup.md) for running the tracker and client locally.
