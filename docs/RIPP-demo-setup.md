# Test RIPP locally on Windows

Start with the updated `ripp-server`, `ripp-client`, and `ripp-web` checkouts side by side in one `ripp` folder. Use Windows x64, JDK 25 with `jpackage`, and Maven. Run all PowerShell commands from the `ripp` folder unless a step says otherwise.

## 1. Configure and build

Save this as `ripp-demo.env` in the `ripp` folder. The catalogue, tracker, and client pick it up automatically from the working directory or application directory and their parents. Settings in the file take precedence over matching environment variables. Relative paths in the file are resolved from the file's directory. Both signing-key settings use the same value for this local test.

~~~dotenv
RIPP_WEB_BIND_HOST=127.0.0.1
RIPP_WEB_PORT=7080
RIPP_WEB_DB_PATH=.demo/catalogue.db
RIPP_WEB_FRONTEND_DIR=ripp-web/ripp-web-frontend/public
RIPP_WEB_WINDOWS_PACKAGE=ripp-client/target/RIPP-Windows-x64.zip
RIPP_WEB_TRACKER_ID=local-demo
RIPP_WEB_TRACKER_BASE_URL=http://127.0.0.1:7070/
RIPP_WEB_TRACKER_SIGNING_KEY=local-demo-signing-key-for-testing-only
RIPP_TRACKER_BIND_HOST=127.0.0.1
RIPP_TRACKER_PORT=7070
RIPP_CATALOGUE_URL=http://127.0.0.1:7080/
RIPP_CATALOGUE_TRACKER_ID=local-demo
RIPP_CATALOGUE_SIGNING_KEY=local-demo-signing-key-for-testing-only
RIPP_TRACKER_BASE_URL=http://127.0.0.1:7070/
RIPP_CLIENT_SEED_DIR=local-test/seeder/Downloads
~~~

Build once:

~~~powershell
mvn -f .\ripp-server\pom.xml package org.apache.maven.plugins:maven-dependency-plugin:3.10.0:copy-dependencies '-DincludeScope=runtime'
mvn -f .\ripp-web\ripp-web-backend\pom.xml package
mvn -f .\ripp-client\pom.xml package
.\ripp-client\packaging\Build-WindowsPackage.ps1
~~~

## 2. Start the catalogue, tracker, and seeder

Open three PowerShell windows in the `ripp` folder. Run one block per window, in this order. Leave all three running.

**Catalogue**

~~~powershell
java --enable-native-access=ALL-UNNAMED -jar .\ripp-web\ripp-web-backend\target\ripp-web-backend-1.0-SNAPSHOT.jar
~~~

**Tracker**

~~~powershell
java --enable-native-access=ALL-UNNAMED -cp 'ripp-server\target\classes;ripp-server\target\dependency\*' mk.ripp.Main
~~~

**Seeder**

~~~powershell
New-Item -ItemType Directory -Force .\local-test\seeder\Downloads | Out-Null
Set-Content .\local-test\seeder\Downloads\demo.txt 'RIPP local transfer test'
java --enable-native-access=ALL-UNNAMED -cp 'ripp-client\target\ripp-client-1.0-SNAPSHOT.jar;ripp-client\target\dependency\*' mk.ripp.Main seed
~~~

Enter the number beside `demo.txt`. You can also put a PDF in the seeder’s `Downloads` folder and select it instead.

In IntelliJ, use an **Application** configuration for each module. Run `mk.ripp.web.Main` for the catalogue and `mk.ripp.Main` for the tracker and client, with each configuration using its own module's classpath. Add `--enable-native-access=ALL-UNNAMED` under **VM options** and set the client's **Program arguments** to `seed`. Put the test file in the folder named by `RIPP_CLIENT_SEED_DIR`.

## 3. Run the downloader

1. Open the [local catalogue](http://127.0.0.1:7080/) and select `demo.txt`. Check for **1 seeder available**.
2. Click **Download RIPP for Windows x64** and extract the ZIP. Open PowerShell in the extracted folder beside `Install-RIPP.ps1` and run the installer once:

   ~~~powershell
   .\Install-RIPP.ps1 -CatalogueBaseUrl 'http://127.0.0.1:7080/'
   ~~~

3. Back on the detail page, click **Open in RIPP** and accept the browser prompt. Create `local-test\downloader`, choose it in the popup, and click **Download**. Wait for **Saved to …**.
4. From the workspace root, compare the two SHA-256 hashes. Use the actual download path if you chose a different folder.

   ~~~powershell
   Get-FileHash -Algorithm SHA256 .\local-test\seeder\Downloads\demo.txt, .\local-test\downloader\demo.txt
   ~~~
