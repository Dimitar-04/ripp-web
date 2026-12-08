package mk.ripp.web;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class SeederLookup {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Clock clock;

    SeederLookup(Clock clock) {
        this.clock = clock;
    }

    Availability check(URI tracker, UUID ripId) throws InterruptedException {
        String base = tracker.toASCIIString();
        URI endpoint = URI.create(base + (base.endsWith("/") ? "" : "/") + "rips/" + ripId + "/seeders");
        var request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT).header("Accept", "application/json").build();
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            // Also bound the wait for a response that sends headers but stalls while sending its body.
            var response = pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() == 200) {
                List<UUID> ids = readIds(response.body());
                return new Availability("known", ids.size(), ids, checkedAt());
            }
        } catch (TimeoutException e) {
            pending.cancel(true);
        } catch (InterruptedException e) {
            pending.cancel(true);
            throw e;
        } catch (ExecutionException | IOException | IllegalArgumentException ignored) {
            // Transport errors and malformed responses both mean availability is unknown.
        }
        return new Availability("unknown", null, null, checkedAt());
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
}
