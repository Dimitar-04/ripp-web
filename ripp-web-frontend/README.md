# RIPP web frontend

The browser project lives in `public/`. The catalogue shows one result for copies with matching file sizes, chunk sizes, and chunk hashes. Search by any published filename or rip ID. The result and detail page show the combined live seeder count, counting a seeder once even if it announced several copies on its tracker. **Refresh** checks availability again. **Copy rip ID** copies the selected source's ID for the Java client's download prompt.

**Open in RIPP** passes the selected tracker and rip IDs to the Windows client when a `ripp:` protocol handler is registered. The page keeps the setup guidance and **Copy rip ID** available after launch. Set `RIPP_WEB_WINDOWS_PACKAGE` on the backend to show the ZIP download beside **Open in RIPP**. The ZIP includes Windows setup instructions and prompts for the catalogue URL when installed.

For local development, configure the backend to serve `public/` and open the backend's URL in your browser. The pages and the catalogue API use the same origin. See the [backend setup](../ripp-web-backend/README.md#local-setup).
