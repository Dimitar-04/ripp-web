package mk.ripp.web;

import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import io.javalin.http.NotFoundResponse;
import mk.ripp.web.CatalogueStore.RipKey;

import java.net.URI;
import java.sql.SQLException;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

final class CatalogueController {
    private final CatalogueStore store;
    private final SeederLookup seeders;
    private final Map<String, Settings.Tracker> trackers;
    private final String windowsPackageUrl;

    CatalogueController(CatalogueStore store, SeederLookup seeders, Map<String, Settings.Tracker> trackers,
                        String windowsPackageUrl) {
        this.store = store;
        this.seeders = seeders;
        this.trackers = trackers;
        this.windowsPackageUrl = windowsPackageUrl;
    }

    void list(Context ctx) throws SQLException {
        String query = Objects.requireNonNullElse(ctx.queryParam("q"), "").strip();
        ctx.json(store.list(query, "true".equals(ctx.queryParam("grouped"))));
    }

    void details(Context ctx) throws SQLException {
        RipKey key = ripKey(ctx);
        var rip = store.details(key.trackerId(), key.ripId())
                .orElseThrow(() -> new NotFoundResponse("Rip not found on this tracker"));
        var tracker = trackers.get(key.trackerId());
        ctx.json(new RipDetails(rip.trackerId(), rip.ripId(), rip.fileName(), rip.fileSize(),
                rip.chunkSize(), rip.chunkCount(), tracker == null ? null : tracker.baseUrl(), windowsPackageUrl));
    }

    private record RipDetails(String trackerId, UUID ripId, String fileName, long fileSize,
                              int chunkSize, int chunkCount, URI trackerBaseUrl, String windowsPackageUrl) {}

    void availability(Context ctx) throws SQLException, InterruptedException {
        RipKey key = ripKey(ctx);
        var tracker = store.trackerUrl(key.trackerId(), key.ripId())
                .orElseThrow(() -> new NotFoundResponse("Rip not found on this tracker"));
        ctx.header("Cache-Control", "no-store");
        ctx.json(seeders.check(tracker, key.ripId()));
    }

    void groupAvailability(Context ctx) throws SQLException, InterruptedException {
        RipKey key = ripKey(ctx);
        var members = store.groupMembers(key);
        if (members.isEmpty()) {
            throw new NotFoundResponse("Rip not found on this tracker");
        }
        var sources = members.stream()
                .filter(member -> trackers.containsKey(member.trackerId()))
                .map(member -> new SeederLookup.Source(member, trackers.get(member.trackerId()).baseUrl()))
                .toList();
        ctx.header("Cache-Control", "no-store");
        ctx.json(seeders.checkGroup(key, sources));
    }

    private static RipKey ripKey(Context ctx) {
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
