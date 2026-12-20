package mk.ripp.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.javalin.http.*;
import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

final class CatalogueController {
    private final TrackerRegistry registry;
    private final TrackerLookup lookup;
    private final String windowsPackageUrl;

    CatalogueController(TrackerRegistry registry, TrackerLookup lookup, String windowsPackageUrl) {
        this.registry = registry;
        this.lookup = lookup;
        this.windowsPackageUrl = windowsPackageUrl;
    }

    record Listing(String trackerId, String tracker, UUID ripId, String fileName, long fileSize, int seederCount,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String ripName) {}
    record Results(List<Listing> items, int responding, int enabled) {}

    record SeedTarget(String trackerId, URI trackerBaseUrl, String windowsPackageUrl) {}

    void seed(Context ctx) {
        ctx.header("Cache-Control", "no-store");
        var tracker = registry.all().stream().filter(TrackerRegistry.Tracker::available).findFirst();
        ctx.json(tracker.map(t -> new SeedTarget(t.id, t.url, windowsPackageUrl))
                .orElseGet(() -> new SeedTarget(null, null, windowsPackageUrl)));
    }

    void list(Context ctx) throws InterruptedException {
        String query = ctx.queryParam("q");
        if (query == null || query.length() > 256 || !query.matches("(?s).*[\\p{L}\\p{N}\\p{M}].*")) {
            throw new BadRequestResponse("Enter a rip name, filename or rip ID up to 256 characters");
        }
        var trackers = registry.all();
        var replies = lookup.search(trackers, query.strip());
        var items = replies.stream().flatMap(reply -> reply.items().stream().map(row ->
                new Listing(reply.tracker().id, reply.tracker().url.getAuthority() + reply.tracker().url.getPath().replaceFirst("/$", ""), row.ripId(),
                        row.fileName(), row.fileSize(), row.seederCount(), row.ripName())))
                .sorted(Comparator.comparingInt(Listing::seederCount).reversed()
                        .thenComparing(Listing::fileName).thenComparing(row -> row.ripId().toString())
                        .thenComparing(Listing::trackerId))
                .limit(25).toList();
        ctx.header("Cache-Control", "no-store");
        ctx.json(new Results(items, replies.size(), trackers.size()));
    }

    record Details(String trackerId, UUID ripId, String fileName, long fileSize, int chunkSize,
                   int chunkCount, int seederCount, URI trackerBaseUrl, String windowsPackageUrl,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String ripName) {}

    void details(Context ctx) throws InterruptedException {
        ctx.header("Cache-Control", "no-store");
        String id = ctx.pathParam("trackerId");
        var tracker = registry.all().stream().filter(t -> t.id.equals(id)).findFirst()
                .orElseThrow(() -> new NotFoundResponse("Unknown tracker"));
        UUID rip;
        try {
            rip = UUID.fromString(ctx.pathParam("ripId"));
        } catch (IllegalArgumentException e) {
            throw new BadRequestResponse("Invalid rip ID");
        }
        var replies = lookup.search(List.of(tracker), rip.toString());
        if (replies.isEmpty()) {
            ctx.status(503);
            return;
        }
        var rows = replies.getFirst().items();
        if (rows.isEmpty()) throw new NotFoundResponse("Rip not found");
        var row = rows.getFirst();
        if (rows.size() != 1 || !rip.equals(row.ripId())) {
            ctx.status(502);
            return;
        }
        ctx.json(new Details(id, rip, row.fileName(), row.fileSize(), row.chunkSize(), row.chunkCount(),
                row.seederCount(), tracker.url, windowsPackageUrl, row.ripName()));
    }
}
