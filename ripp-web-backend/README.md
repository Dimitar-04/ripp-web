# RIPP web backend

This Maven service accepts tracker registrations and signed rip metadata, serves the SQLite-backed catalogue, and checks live seeder availability on demand.

## Local setup

Use JDK 24 or newer and Maven. Run these commands from the `ripp-web` repository root in PowerShell. The credential values are local placeholders.

```powershell
$env:RIPP_WEB_TRACKER_ID = 'local-tracker'
$env:RIPP_WEB_TRACKER_BASE_URL = 'http://localhost:7070'
$env:RIPP_WEB_TRACKER_SIGNING_KEY = 'replace-with-a-random-webhook-signing-key'
$env:RIPP_WEB_FRONTEND_DIR = (Resolve-Path './ripp-web-frontend/public').Path

mvn -f ripp-web-backend/pom.xml package
java -jar ripp-web-backend/target/ripp-web-backend-1.0-SNAPSHOT.jar
```

Open `http://localhost:7080/` to browse the catalogue or request `GET /health` to check that the service is responding. Keep the generated `target/dependency/` directory alongside the JAR if you move the build.

| Variable | Purpose | Default |
| --- | --- | --- |
| `RIPP_WEB_PORT` | Listening port, 1–65535 | `7080` |
| `RIPP_WEB_DB_PATH` | SQLite file, relative to the startup directory or absolute | `data/ripp-web.db` |
| `RIPP_WEB_FRONTEND_DIR` | Frontend public directory containing `index.html` | Optional |
| `RIPP_WEB_WINDOWS_PACKAGE` | Path to the built Windows x64 client ZIP | Optional |
| `RIPP_WEB_TRACKERS_FILE` | JSON file containing trusted trackers, URLs and signing keys | Optional, in place of the three single-tracker variables |
| `RIPP_WEB_TRACKER_ID` | Trusted tracker identity, 1–64 ASCII letters, digits, underscores or hyphens | Required in single-tracker mode |
| `RIPP_WEB_TRACKER_BASE_URL` | Trusted tracker HTTP(S) base URL, without credentials, query or fragment | Required in single-tracker mode |
| `RIPP_WEB_TRACKER_SIGNING_KEY` | HMAC key with at least 32 UTF-8 bytes | Required in single-tracker mode |

The backend can start without any configured trackers and accept registrations. Use independently generated signing keys and HTTPS when traffic leaves the local machine.

### Configure multiple trackers

Set `RIPP_WEB_TRACKERS_FILE` to the path of a JSON file and unset the three single-tracker variables above. Each entry uses the same validation rules as the single-tracker variables. For local testing, you can put the file in the backend's Git-ignored `data/` directory. The signing keys below are placeholders.

```json
[
  {
    "id": "tracker-a",
    "baseUrl": "http://localhost:7070",
    "signingKey": "replace-with-tracker-a-webhook-signing-key"
  },
  {
    "id": "tracker-b",
    "baseUrl": "http://localhost:7071",
    "signingKey": "replace-with-tracker-b-webhook-signing-key"
  }
]
```

The catalogue operator configures a tracker ID, base URL and signing key when granting webhook access and shares that key with the tracker operator over a secure channel. Tracker IDs and signing keys must be unique. The backend reads the file at startup. After adding a tracker or changing its base URL, restart the catalogue and have that tracker register again to save the configured URL.

## Catalogue API

| Method and path | Response |
| --- | --- |
| `GET /api/catalogue/rips?q=...` | Saved rips, newest registration first. Omit `q` to list all. Search matches a case-insensitive part of the file name or a complete UUID. |
| `GET /api/catalogue/rips?grouped=true&q=...` | One result per file fingerprint, using the newest registration that matches the search. |
| `GET /api/catalogue/rips/{trackerId}/{ripId}` | Saved metadata for one tracker and rip. A rip UUID can appear under more than one tracker. |
| `GET /api/catalogue/rips/{trackerId}/{ripId}/availability` | Live availability from the announcing tracker, with a three-second timeout. |
| `GET /api/catalogue/rips/{trackerId}/{ripId}/group-availability` | Live seeder count across configured trackers for the matching file, plus the selected download source. |

List and detail responses include `trackerId`, `ripId`, `fileName`, `fileSize`, `chunkSize`, and `chunkCount`. The detail response also includes `trackerBaseUrl` from the current tracker configuration. It is null for a tracker with saved rips whose configuration has been removed. Configure the URL so it is reachable from the peer's PC for both HTTP and WebSocket connections. Details and availability return `404` for a valid pair that is absent from the catalogue and `400` for an invalid ID.

If `RIPP_WEB_WINDOWS_PACKAGE` points to the ZIP from the client build, details also expose `windowsPackageUrl`, and `GET /downloads/RIPP-Windows-x64.zip` serves it as an attachment. The frontend links to that download beside **Open in RIPP**.

Availability responses include `status`, `seederCount`, `seederIds`, and an ISO-8601 UTC `checkedAt` timestamp. A successful tracker lookup returns `status: "known"`. An empty result has a count of zero and an empty array. A failed lookup returns HTTP `200` with `status: "unknown"` and null count and IDs. Every check contacts the stored tracker URL again and leaves the database untouched.

The catalogue groups identical file sizes, chunk sizes, and ordered SHA-256 chunk hashes. Filenames and rip IDs remain searchable, and existing databases are backfilled at startup. Group availability counts each `(trackerId, seederId)` once across the matching registrations. It returns `known` when every source check succeeds, `partial` when some succeed, and `unknown` with a null count when none succeed. The `download` field identifies the preferred live pair, or a randomly selected live pair when the preferred one is unavailable. If no source has known live seeders, it falls back to a configured pair when available.

## Tracker contract

### Register the tracker

Send a bodyless `POST /api/tracker/register` with a case-sensitive `X-Ripp-Tracker-Id` header. Registration requires only the tracker ID. A valid ID returns `204 No Content`, and a missing or malformed ID returns `400`.

A configured tracker gets its configured base URL saved. Registration records an unconfigured tracker ID as pending. Webhook access requires a configured signing key and registration after that configuration is loaded. Repeating registration preserves stored rips and suspension state.

### Deliver rip metadata

Send `POST /api/tracker/events` with the exact UTF-8 JSON bytes used to compute the signature. Maximum body size is 16 MiB.

| Header | Value |
| --- | --- |
| `Content-Type` | `application/json` |
| `X-Ripp-Tracker-Id` | Configured tracker identity, case-sensitive |
| `X-Ripp-Timestamp` | Unix time in whole seconds, decimal without a sign or leading zeros, within 300 seconds of catalogue time |
| `X-Ripp-Signature` | `sha256=` followed by the lowercase hexadecimal HMAC-SHA256 digest |

Compute the HMAC using the UTF-8 bytes of the signing key for the tracker identified by `X-Ripp-Tracker-Id`. The signed bytes are the UTF-8 timestamp, one LF byte (`0x0a`), the UTF-8 tracker ID, one LF byte, and the raw request body. Any trailing newline in the body is part of the signature input. On retry, generate a current timestamp and sign the request again.

Example event for a one-byte file containing the letter `a`.

```json
{
  "type": "rip.registered",
  "ripId": "d1fa93c2-1e3e-4a1e-bccd-181e27438bca",
  "fileName": "example.txt",
  "fileSize": 1,
  "chunkSize": 524288,
  "chunkCount": 1,
  "chunkHashes": ["ypeBEsobvcr6wjGzmiPcTaeG7/gUfE5yuYB3ha/uSLs="]
}
```

- Send one JSON object with unique field names. The only supported event type is `rip.registered`. Additional fields are ignored.
- Use an 8-4-4-4-12 UUID for `ripId` and a nonblank Unicode file name of at most 255 UTF-16 code units. The catalogue preserves the supplied name.
- Use JSON integers. `fileSize` is a nonnegative signed 64-bit byte count, `chunkSize` is a positive signed 32-bit byte count, and `chunkCount` is a nonnegative signed 32-bit count equal to `ceil(fileSize / chunkSize)`.
- Supply one padded standard Base64 SHA-256 digest per chunk in file order. Empty files use `0` chunks and `[]` for their hashes.
- A rip is keyed by its tracker ID and UUID. The first accepted metadata for a rip is retained. Repeating the same metadata succeeds even if the JSON formatting or field order differs.

| Response | Meaning and retry behavior |
| --- | --- |
| `201` | Rip stored. Delivery is complete. |
| `200` | Identical rip already stored. Delivery is complete. |
| `400` or `415` | Invalid JSON, metadata or media type. Correct the request before resending. |
| `401` | Invalid tracker ID, signature or timestamp. Check configuration, signing and clock skew. |
| `409` | Register and retry for JSON code `tracker_not_registered`. For `rip_metadata_conflict`, investigate the conflicting rip ID before resending. |
| `413` | Event exceeds the request limit. |
| `429` | Tracker is suspended. Wait the number of seconds in `Retry-After`, then sign a fresh request. |
| `5xx`, timeout or connection failure | Retry with backoff. The prior delivery may have committed. |

Five consecutive authenticated invalid events from a registered tracker trigger a five-minute suspension. Invalid JSON, metadata, media types and conflicting rip IDs count toward the limit. An accepted event, including a duplicate, clears the count. Authentication failures and oversized requests do not count. The fifth invalid event and subsequent authenticated events during suspension return `429`. The suspension survives service restarts and expires automatically.
