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

## Coverage

Set `$env:RIPP_SWING_TEST = '1'` before `npm test` to include the desktop smoke test. It opens Swing windows, selects a generated file, publishes a rip, downloads it over WebRTC, checks the bytes, and verifies the seeder count as both windows close. It requires a graphical desktop and the native WebRTC dependency. It leaves the Windows protocol handler and clipboard unchanged.

- The backend Maven build runs JUnit tests for registry persistence, disabled entries, refresh expiry, independent search cooldowns, and address restrictions. Run just those checks with `mvn -f ripp-web/ripp-web-backend/pom.xml test` from the workspace root.
- The Node suite launches the packaged web backend and two real tracker processes on temporary loopback ports. Each has an isolated working directory. The suite publishes metadata, announces peers over WebSockets and checks duplicate IDs, Unicode queries, ranking and the 25-row limit.
- Chrome checks the seed link, submits a search, selects one of two matching listings and reads the generated download link. The Java client's `--inspect-download` resolves that link and fetches metadata.
- Controlled HTTP sources exercise proof validation, parallel lookups, UUID collisions, incomplete results, malformed responses and timeouts. The final test restarts the catalogue and waits for both real trackers to renew. Allow about one minute for the refresh interval.
- The suite shuts down its child processes and removes its temporary directory on completion. No running demo is required. Rebuild the affected projects after source changes before rerunning the integration suite.
