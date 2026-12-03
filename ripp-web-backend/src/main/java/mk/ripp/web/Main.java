package mk.ripp.web;

import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;

import java.time.Clock;
import java.util.Map;

public final class Main {
    public static void main(String[] args) throws Exception {
        Settings settings = Settings.fromEnvironment(System.getenv());
        CatalogueStore store = new CatalogueStore(settings.databasePath());
        TrackerController tracker = new TrackerController(settings, store, Clock.systemUTC());

        Javalin.create(config -> {
            config.routes.get("/health", ctx -> ctx.json(Map.of("status", "ok")));
            config.routes.post("/api/tracker/register", tracker::register);
            config.routes.post("/api/tracker/events", tracker::event);
            if (settings.frontendPath() != null) {
                config.staticFiles.add(settings.frontendPath().toString(), Location.EXTERNAL);
            }
        }).start(settings.port());
    }
}
