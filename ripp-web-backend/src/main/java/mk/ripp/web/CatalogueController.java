package mk.ripp.web;

import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import io.javalin.http.NotFoundResponse;

import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

final class CatalogueController {
    private final CatalogueStore store;
    private final SeederLookup seeders;

    CatalogueController(CatalogueStore store, SeederLookup seeders) {
        this.store = store;
        this.seeders = seeders;
    }

    void list(Context ctx) throws SQLException {
        String query = Objects.requireNonNullElse(ctx.queryParam("q"), "").strip();
        ctx.json(store.list(query));
    }

    void details(Context ctx) throws SQLException {
        RipKey key = RipKey.fromPath(ctx);
        ctx.json(store.details(key.trackerId(), key.ripId())
                .orElseThrow(() -> new NotFoundResponse("Rip not found on this tracker")));
    }

    void availability(Context ctx) throws SQLException, InterruptedException {
        RipKey key = RipKey.fromPath(ctx);
        var tracker = store.trackerUrl(key.trackerId(), key.ripId())
                .orElseThrow(() -> new NotFoundResponse("Rip not found on this tracker"));
        ctx.header("Cache-Control", "no-store");
        ctx.json(seeders.check(tracker, key.ripId()));
    }

    private record RipKey(String trackerId, UUID ripId) {
        static RipKey fromPath(Context ctx) {
            String trackerId = ctx.pathParam("trackerId");
            if (!Settings.validTrackerId(trackerId)) {
                throw new BadRequestResponse("Invalid tracker ID");
            }
            String value = ctx.pathParam("ripId");
            try {
                UUID id = UUID.fromString(value);
                if (id.toString().equalsIgnoreCase(value)) {
                    return new RipKey(trackerId, id);
                }
            } catch (IllegalArgumentException ignored) {
                // Report the required UUID format below.
            }
            throw new BadRequestResponse("Rip ID must be a UUID in 8-4-4-4-12 form");
        }
    }
}
