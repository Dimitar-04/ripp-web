package mk.ripp.web;

import io.javalin.http.Context;
import mk.ripp.net.PublicDns;
import java.net.URI;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;

final class TrackerController {
    private final TrackerRegistry registry;
    private final TrackerLookup lookup;
    private final String demoHost;
    private final Semaphore callbacks = new Semaphore(8);
    private final Map<String, Integer> attempts = new HashMap<>();
    private long minute;

    TrackerController(TrackerRegistry registry, TrackerLookup lookup, String demoHost) {
        this.registry = registry;
        this.lookup = lookup;
        this.demoHost = demoHost;
    }

    private synchronized boolean allowed(String ip) {
        long now = System.currentTimeMillis() / 60000;
        if (now != minute) {
            attempts.clear();
            minute = now;
        }
        return attempts.size() < 10000 && attempts.merge(ip, 1, Integer::sum) <= 60;
    }

    public record Registration(String baseUrl, String proof) {}

    void register(Context ctx) throws SQLException {
        if (!allowed(ctx.ip()) || !callbacks.tryAcquire()) {
            ctx.status(429);
            return;
        }
        try {
            if (ctx.contentLength() < 1 || ctx.contentLength() > 2048) {
                ctx.status(413);
                return;
            }
            var body = ctx.bodyAsClass(Registration.class);
            if (body == null || body.baseUrl() == null || body.proof() == null
                    || !UUID.fromString(body.proof()).toString().equals(body.proof())) {
                ctx.status(400);
                return;
            }
            URI url = PublicDns.tracker(URI.create(body.baseUrl()), demoHost);
            if (!lookup.verify(url, body.proof())) {
                ctx.status(403);
                return;
            }
            String id = registry.register(url);
            if (id == null) ctx.status(403);
            else ctx.json(Map.of("trackerId", id));
        } catch (IllegalArgumentException e) {
            ctx.status(400);
        } finally {
            callbacks.release();
        }
    }
}
