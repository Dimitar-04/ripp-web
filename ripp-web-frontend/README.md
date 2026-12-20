# RIPP catalogue frontend

Point `RIPP_WEB_FRONTEND_DIR` at this repository's `ripp-web-frontend/public` folder. The Java backend serves the HTML, CSS and JavaScript on the API origin. No frontend build is required.

Search by rip name, filename or exact rip UUID. The first 25 matching listings are ranked by reported seeders. A named rip displays its title in the results and its original filename on the details page. Coverage shows how many registered trackers responded. Each row opens its own tracker and rip. Refresh the detail page for a new count. Open in RIPP hands the pair to the Windows client. Copy rip ID remains available for CLI users connected to that tracker.

**Seed a rip** opens the installed client with `ripp://seed`. File selection, publication and peer connections happen in the client. Set `RIPP_WEB_WINDOWS_PACKAGE` on the backend to offer the installer when visitors click the link.

See [local setup](../docs/RIPP-demo-setup.md).
