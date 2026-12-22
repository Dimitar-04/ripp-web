# RIPP catalogue service

Build with JDK 25 and Maven using `mvn package`. Keep the generated dependency folder beside the JAR. See [Windows setup](../docs/RIPP-demo-setup.md) for a complete local configuration.

## Configuration

| Variable | Purpose |
| --- | --- |
| RIPP_WEB_DB_PATH | Fresh tracker registry, default `data/registry.db`. Keep legacy catalogue databases separate. |
| RIPP_WEB_BIND_HOST, RIPP_WEB_PORT | Listener address and port, default port 7080 |
| RIPP_WEB_FRONTEND_DIR | Optional directory containing the public frontend |
| RIPP_WEB_WINDOWS_PACKAGE | Optional path to the Windows ZIP |
| RIPP_WEB_TRACKER_URL | Optional preferred tracker for searches and seeding. No registration refresh required. Use HTTPS or an explicit public HTTP IP such as `http://34.118.24.236:7070/`. HTTP sends queries and results in cleartext. |
| RIPP_WEB_DEMO_HOST | Local demo only. Allows HTTP trackers on this exact loopback or private IP. Leave unset on public servers. |

## Registration

Any tracker can submit `POST /api/tracker/register` with JSON fields `baseUrl` and `proof` (a fresh UUID). Supply Content-Length, up to 2048 bytes. During the request serve the same value as plain text at `api/registration/proof` under that base. A successful callback returns JSON containing `trackerId`. Use a public HTTPS URL with no credentials, query, fragment or redirects. Base path segments may contain letters, digits, underscores and hyphens. Use an HTTPS reverse proxy in front of the public catalogue and tracker.

SQLite retains the generated ID, URL and enabled flag. Repeat registrations every 60 seconds. After 180 seconds of silence the entry expires from search. Last-seen times are in memory, so wait for the next registration after restart. A new registry assigns new IDs. Disable a source by setting its enabled flag to zero while the service is stopped.

## Queries

- `GET /health` reports service health.
- `GET /api/catalogue/seed` returns the first available registered tracker's `trackerId` and `trackerBaseUrl`, plus the optional `windowsPackageUrl`. Both tracker fields are null when no tracker has a current registration outside the search cooldown.
- `GET /api/catalogue/rips?q=...` returns items, responding and enabled counts. The service asks up to eight trackers concurrently per search with a shared 64-call cap and three-second budget. Each source reports its own counts. The combined list retains up to 25 rows. Failed lookups trigger a 30-second cooldown.
- `GET /api/catalogue/rips/{trackerId}/{ripId}` queries the selected tracker for that UUID. Missing rips return 404 and unavailable trackers return 503.
- `GET /downloads/RIPP-Windows-x64.zip` is available when configured.

Each search shares the query with participating trackers. Endpoint verification does not establish file safety or the accuracy of reported counts.

## Tests

Run `mvn test` for registry and destination checks. See the [federated search suite](../tests/README.md) for the multi-tracker, browser and client checks.
