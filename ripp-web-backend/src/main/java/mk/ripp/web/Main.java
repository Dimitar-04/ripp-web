package mk.ripp.web;

import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;
import mk.ripp.config.DemoEnvironment;

import java.nio.file.Files;
import java.time.Clock;
import java.util.Map;

public final class Main {
    private static final String WINDOWS_DOWNLOAD = "/downloads/RIPP-Windows-x64.zip";

    public static void main(String[] args) throws Exception {
        var env = DemoEnvironment.load("RIPP_WEB_DB_PATH", "RIPP_WEB_FRONTEND_DIR",
                "RIPP_WEB_WINDOWS_PACKAGE", "RIPP_WEB_TRACKERS_FILE");
        Settings settings = Settings.fromEnvironment(env);
        String bindHost = env.get("RIPP_WEB_BIND_HOST");
        CatalogueStore store = new CatalogueStore(settings.databasePath());
        Clock clock = Clock.systemUTC();
        TrackerController tracker = new TrackerController(settings, store, clock);
        SeederLookup seeders = new SeederLookup(clock);
        var windowsPackage = settings.windowsPackage();
        CatalogueController catalogue = new CatalogueController(store, seeders, settings.trackers(),
                windowsPackage == null ? null : WINDOWS_DOWNLOAD);

        var app = Javalin.create(config -> {
            config.routes.get("/health", ctx -> ctx.json(Map.of("status", "ok")));
            config.routes.post("/api/tracker/register", tracker::register);
            config.routes.post("/api/tracker/events", tracker::event);
            config.routes.get("/api/catalogue/rips", catalogue::list);
            config.routes.get("/api/catalogue/rips/{trackerId}/{ripId}", catalogue::details);
            config.routes.get("/api/catalogue/rips/{trackerId}/{ripId}/availability", catalogue::availability);
            config.routes.get("/api/catalogue/rips/{trackerId}/{ripId}/group-availability", catalogue::groupAvailability);
            if (windowsPackage != null) {
                config.routes.get(WINDOWS_DOWNLOAD, ctx -> {
                    ctx.contentType("application/zip");
                    ctx.header("Content-Disposition", "attachment; filename=RIPP-Windows-x64.zip");
                    ctx.result(Files.newInputStream(windowsPackage));
                });
            }
            config.events.serverStopping(seeders::close);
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
