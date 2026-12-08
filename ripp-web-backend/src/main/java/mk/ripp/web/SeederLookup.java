package mk.ripp.web;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import mk.ripp.web.CatalogueStore.RipKey;
import mk.ripp.web.CatalogueStore.RipSource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class SeederLookup {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final int BATCH_SIZE = 16;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Clock clock;

    SeederLookup(Clock clock) {
        this.clock = clock;
    }

    Availability check(URI tracker, UUID ripId) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        List<UUID> ids = await(request(tracker, ripId), deadline);
        return ids == null ? new Availability("unknown", null, null, checkedAt())
                : new Availability("known", ids.size(), ids, checkedAt());
    }

    GroupAvailability checkGroup(RipKey preferred, List<Source> sources) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        var peers = new HashSet<PeerKey>();
        var live = new ArrayList<RipSource>();
        int known = 0;
        for (int offset = 0; offset < sources.size() && System.nanoTime() < deadline; offset += BATCH_SIZE) {
            var batch = sources.subList(offset, Math.min(offset + BATCH_SIZE, sources.size()));
            var pending = batch.stream().map(source -> request(source.address(), source.rip().ripId())).toList();
            try {
                for (int i = 0; i < batch.size(); i++) {
                    List<UUID> ids = await(pending.get(i), deadline);
                    if (ids != null) {
                        known++;
                        RipSource rip = batch.get(i).rip();
                        if (!ids.isEmpty()) {
                            live.add(rip);
                        }
                        for (UUID id : ids) {
                            peers.add(new PeerKey(rip.trackerId(), id));
                        }
                    }
                }
            } finally {
                pending.forEach(future -> future.cancel(true));
            }
        }
        RipSource selected = chooseSource(preferred, sources, live);
        String status = known == 0 ? "unknown" : known == sources.size() ? "known" : "partial";
        return new GroupAvailability(status, known == 0 ? null : peers.size(), selected, checkedAt());
    }

    private static RipSource chooseSource(RipKey preferred, List<Source> sources, List<RipSource> live) {
        if (live.isEmpty()) {
            return sources.stream().map(Source::rip).filter(rip -> preferred.equals(rip.key())).findFirst()
                    .orElse(sources.isEmpty() ? null : sources.getFirst().rip());
        }
        return live.stream().filter(rip -> preferred.equals(rip.key())).findFirst()
                .orElseGet(() -> live.get(ThreadLocalRandom.current().nextInt(live.size())));
    }

    private CompletableFuture<HttpResponse<byte[]>> request(URI tracker, UUID ripId) {
        String base = tracker.toASCIIString();
        URI endpoint = URI.create(base + (base.endsWith("/") ? "" : "/") + "rips/" + ripId + "/seeders");
        var request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT).header("Accept", "application/json").build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private List<UUID> await(CompletableFuture<HttpResponse<byte[]>> pending, long deadline) throws InterruptedException {
        try {
            // Also bound the wait for a response that sends headers but stalls while sending its body.
            var response = pending.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (response.statusCode() == 200) {
                return readIds(response.body());
            }
        } catch (TimeoutException e) {
            pending.cancel(true);
        } catch (InterruptedException e) {
            pending.cancel(true);
            throw e;
        } catch (ExecutionException | IOException | IllegalArgumentException ignored) {
            // Transport errors and malformed responses both mean availability is unknown.
        }
        return null;
    }

    private List<UUID> readIds(byte[] body) throws IOException {
        var array = json.readTree(body);
        if (array == null || !array.isArray()) {
            throw new IOException("Expected an array of seeder IDs");
        }
        List<UUID> ids = new ArrayList<>();
        for (var entry : array) {
            String value = entry.textValue();
            if (value == null) {
                throw new IOException("Expected a seeder UUID");
            }
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) {
                throw new IOException("Expected a seeder UUID");
            }
            ids.add(id);
        }
        return ids;
    }

    private String checkedAt() {
        return clock.instant().toString();
    }

    void close() {
        http.shutdownNow();
    }

    record Availability(String status, Integer seederCount, List<UUID> seederIds, String checkedAt) {}
    record Source(RipSource rip, URI address) {}
    record GroupAvailability(String status, Integer seederCount, RipSource download, String checkedAt) {}
    private record PeerKey(String trackerId, UUID peerId) {}
}
