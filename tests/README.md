# Federated search tests

Run these commands from the workspace containing the three sibling repositories. Use JDK 25, Maven, Node 22.14 or newer, and Playwright. Set JAVA_HOME to the JDK directory or put Java 25 on PATH.

## Build and run

~~~powershell
mvn -f .\ripp-server\pom.xml package org.apache.maven.plugins:maven-dependency-plugin:3.10.0:copy-dependencies '-DincludeScope=runtime'
mvn -f .\ripp-client\pom.xml package
mvn -f .\ripp-web\ripp-web-backend\pom.xml package
Set-Location .\ripp-web\tests
npm install
npx playwright install chromium
npm test
~~~

To use an installed Chrome instead of downloading Chromium, set `$env:RIPP_BROWSER = 'chrome'` before running `npm test` and omit the browser installation command.

## Chunk swarming

After packaging the client and server, run these commands from the workspace root. The fixture uses Node built-ins, Java 25 and the client's native WebRTC library. No browser is required.

~~~powershell
node ripp-web/tests/swarm.cjs 5
$env:SCENARIO = 'departed'
node ripp-web/tests/swarm.cjs
$env:SCENARIO = 'missing'
node ripp-web/tests/swarm.cjs
Remove-Item Env:SCENARIO
$env:UPGRADED_ORIGIN = '1'
node ripp-web/tests/swarm.cjs
Remove-Item Env:UPGRADED_ORIGIN
~~~

The fixture starts an isolated loopback tracker, one throttled source and three separate desktop transfer processes. It generates 8,388,765 bytes with a fixed seed, 256 full 32 KiB chunks and a 157-byte tail. The origin serializes 10 ms delays before reads. The default benchmark uses the original data channel format on the origin and upgraded channels between downloaders. Host-only ICE avoids an external STUN dependency. Each trial checks all output bytes. Timing includes startup of the download processes.

| Five local trials per version | Original seeder payload, median | File copies sent by origin | Median time for all three |
| --- | ---: | ---: | ---: |
| Sequential client | 25,166,295 bytes | 3.00 | 10.153 s |
| Swarm client | 9,142,429 bytes | 1.09 | 4.806 s |

The original seeder sent **63.7% fewer payload bytes** at the median. The three recipients still needed a combined 25,166,295 bytes. Peer uploads supplied the difference. The figures count file payload submitted to data channels and exclude headers, signaling and transport retransmission. Local timing depends on the throttle and machine. The observed peak for a downloader was five simultaneous requests, one to the legacy origin and two to each partial peer.

- `departed` prepares three complementary partial downloads and disconnects the origin before resuming them. One peer pauses during the exchange, withdraws its registration, then resumes. The three files must finish with zero new origin bytes and all three clients must become complete seeders.
- `missing` omits the tail everywhere. The tracker must show three partial sources and zero seeders while all three jobs wait for a chunk. The origin then reappears and supplies the missing range.
- `UPGRADED_ORIGIN=1` checks one upgraded source and one downloader using the desktop default chunk size, multi-frame responses and a two-request window.
- `BASELINE=1` expects three full uploads from the origin. `CLIENT_CLASSES` and `SERVER_JAR` select alternate builds under each repository's `target` directory. For the sequential comparison the client used the original downloader at `3b7a45f` with the host-only ICE and payload trace changes from `d7ffbed`. The original tracker was built from `d03df45`. Mixed-version trials paired each older component with the updated counterpart.

Run the catalogue regression with `node --test --test-name-pattern="partial peers" ripp-web/tests/federated-search.test.cjs` after the three builds above. It checks separate peer discovery, conflicting roles, promotion, search ranking inputs and disconnect cleanup.

## Coverage

Set `$env:RIPP_SWING_TEST = '1'` before `npm test` to include the desktop smoke test. It opens Swing windows, selects a generated file, publishes a rip, downloads it over WebRTC, checks the bytes, and verifies the seeder count as both windows close. It requires a graphical desktop and the native WebRTC dependency. It leaves the Windows protocol handler and clipboard unchanged.

- The backend Maven build runs JUnit tests for registry persistence, disabled entries, refresh expiry, independent search cooldowns, and address restrictions. Run just those checks with `mvn -f ripp-web/ripp-web-backend/pom.xml test` from the workspace root.
- The Node suite launches the packaged web backend and two real tracker processes on temporary loopback ports. Each has an isolated working directory. The suite publishes metadata, announces peers over WebSockets and checks duplicate IDs, Unicode queries, ranking and the 25-row limit.
- Chrome checks the seed link, submits a search, selects one of two matching listings and reads the generated download link. The Java client's `--inspect-download` resolves that link and fetches metadata.
- Controlled HTTP sources exercise proof validation, parallel lookups, UUID collisions, incomplete results, malformed responses and timeouts. The final test restarts the catalogue and waits for both real trackers to renew. Allow about one minute for the refresh interval.
- The suite shuts down its child processes and removes its temporary directory on completion. No running demo is required. Rebuild the affected projects after source changes before rerunning the integration suite.
