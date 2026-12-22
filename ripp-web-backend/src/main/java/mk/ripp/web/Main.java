package mk.ripp.web;

import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;
import mk.ripp.config.DemoEnvironment;

import java.nio.file.Files;
import java.util.Map;

public final class Main {
    private static final String WINDOWS_DOWNLOAD = "/downloads/RIPP-Windows-x64.zip";

    public static void main(String[] args) throws Exception {
        var env = DemoEnvironment.load("RIPP_WEB_DB_PATH", "RIPP_WEB_FRONTEND_DIR",
                "RIPP_WEB_WINDOWS_PACKAGE");
        Settings settings = Settings.fromEnvironment(env);
        String bindHost = env.get("RIPP_WEB_BIND_HOST");
        var registry = new TrackerRegistry(settings.databasePath());
        String fixedUrl = env.get("RIPP_WEB_TRACKER_URL");
        if (fixedUrl != null && !fixedUrl.isBlank()) registry.pin(fixedUrl.strip());
        var lookup = new TrackerLookup(settings.demoHost());
        var tracker = new TrackerController(registry, lookup, settings.demoHost());
        var windowsPackage = settings.windowsPackage();
        var catalogue = new CatalogueController(registry, lookup, windowsPackage == null ? null : WINDOWS_DOWNLOAD);

        var app = Javalin.create(config -> {
            config.routes.get("/health", ctx -> ctx.json(Map.of("status", "ok")));
            config.routes.post("/api/tracker/register", tracker::register);
            config.routes.get("/api/catalogue/seed", catalogue::seed);
            config.routes.get("/api/catalogue/rips", catalogue::list);
            config.routes.get("/api/catalogue/rips/{trackerId}/{ripId}", catalogue::details);
            if (windowsPackage != null) {
                config.routes.get(WINDOWS_DOWNLOAD, ctx -> {
                    ctx.contentType("application/zip");
                    ctx.header("Content-Disposition", "attachment; filename=RIPP-Windows-x64.zip");
                    ctx.result(Files.newInputStream(windowsPackage));
                });
            }
            config.events.serverStopping(lookup::close);
            config.events.serverStopping(registry::close);
            if (settings.frontendPath() != null) {
                config.staticFiles.add(settings.frontendPath().toString(), Location.EXTERNAL);
            }
        });
        if (bindHost == null || bindHost.isBlank()) {
            app.start(settings.port());
        } else {
            app.start(bindHost.strip(), settings.port());
        }
    }
}
