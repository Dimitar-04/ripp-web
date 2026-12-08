# RIPP web frontend

The browser project lives in `public/`. The catalogue searches saved file metadata by name or rip ID. Each result opens a detail page for that tracker and rip. Opening the page checks seeder availability, and **Refresh** asks the tracker again. Use **Copy rip ID** to take the selected ID to the Java client's download prompt.

For local development, configure the backend to serve `public/` and open the backend's URL in your browser. The pages and the catalogue API use the same origin. See the [backend setup](../ripp-web-backend/README.md#local-setup).
