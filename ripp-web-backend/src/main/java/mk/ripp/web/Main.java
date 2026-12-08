package mk.ripp.web;

import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;

import java.time.Clock;
import java.util.Map;

public final class Main {
    public static void main(String[] args) throws Exception {
        Settings settings = Settings.fromEnvironment(System.getenv());
        CatalogueStore store = new CatalogueStore(settings.databasePath());
        Clock clock = Clock.systemUTC();
        TrackerController tracker = new TrackerController(settings, store, clock);
        SeederLookup seeders = new SeederLookup(clock);
        CatalogueController catalogue = new CatalogueController(store, seeders);

        Javalin.create(config -> {
            config.routes.get("/health", ctx -> ctx.json(Map.of("status", "ok")));
            config.routes.post("/api/tracker/register", tracker::register);
            config.routes.post("/api/tracker/events", tracker::event);
            config.routes.get("/api/catalogue/rips", catalogue::list);
            config.routes.get("/api/catalogue/rips/{trackerId}/{ripId}", catalogue::details);
            config.routes.get("/api/catalogue/rips/{trackerId}/{ripId}/availability", catalogue::availability);
            config.events.serverStopping(seeders::close);
            if (settings.frontendPath() != null) {
                config.staticFiles.add(settings.frontendPath().toString(), Location.EXTERNAL);
            }
        }).start(settings.port());
    }
}
