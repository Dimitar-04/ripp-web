package mk.ripp.web;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import mk.ripp.net.PublicDns;
import mk.ripp.web.TrackerRegistry.Tracker;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

final class TrackerLookup implements AutoCloseable {
    record Summary(@JsonProperty(required = true) UUID ripId, @JsonProperty(required = true) String fileName,
                   @JsonProperty(required = true) long fileSize, @JsonProperty(required = true) int chunkSize,
                   @JsonProperty(required = true) int chunkCount, @JsonProperty(required = true) int seederCount,
                   String ripName) {}
    record Reply(Tracker tracker, List<Summary> items) {}

    private final String demoHost;
    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper json = JsonMapper.builder()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(64, true);

    TrackerLookup(String demoHost) {
        this.demoHost = demoHost;
    }

    private byte[] get(URI url, int limit, long deadline) throws Exception {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new TimeoutException();
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofNanos(left)).build();
        var pending = client.sendAsync(request, info -> new BoundedBody(limit));
        try {
            var response = pending.get(left, TimeUnit.NANOSECONDS);
            if (response.statusCode() != 200) throw new IOException("Tracker unavailable");
            return response.body();
        } finally {
            pending.cancel(true);
        }
    }

    // Java 24 has no BodyHandlers.limiting. Count bytes as they arrive, even without Content-Length.
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining;

        BoundedBody(int limit) {
            remaining = limit;
        }

        @Override public CompletionStage<byte[]> getBody() { return body.getBody(); }
        @Override public void onError(Throwable failure) { body.onError(failure); }
        @Override public void onComplete() { body.onComplete(); }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > remaining) {
                    subscription.cancel();
                    body.onError(new IOException("Tracker response exceeds size limit"));
                    return;
                }
                remaining -= buffer.remaining();
            }
            body.onNext(buffers);
        }
    }

    boolean verify(URI url, String proof) {
        try {
            byte[] body = get(url.resolve("api/registration/proof"), 64,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(3));
            return proof.equals(new String(body, StandardCharsets.US_ASCII));
        } catch (Exception e) {
            return false;
        }
    }

    List<Reply> search(List<Tracker> trackers, String query) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        var available = new ArrayList<>(trackers.stream().filter(Tracker::available).toList());
        // Avoid always dropping the same sources when the deadline cuts a search short.
        Collections.shuffle(available);
        var queue = new ConcurrentLinkedQueue<>(available);
        var results = new ConcurrentLinkedQueue<Reply>();
        String path = "rips/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < Math.min(8, queue.size()); i++) {
            tasks.add(() -> {
                while (!queue.isEmpty() && slots.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    try {
                        Tracker tracker = queue.poll();
                        if (tracker == null || System.nanoTime() >= deadline) break;
                        try {
                            URI base = tracker.pinned ? tracker.url : PublicDns.tracker(tracker.url, demoHost);
                            URI url = base.resolve(path);
                            List<Summary> rows = parse(get(url, 65536, deadline));
                            results.add(new Reply(tracker, rows));
                        } catch (InterruptedException e) {
                            tracker.retry = Instant.now().plusSeconds(30);
                            throw e;
                        } catch (Exception e) {
                            tracker.retry = Instant.now().plusSeconds(30);
                        }
                    } finally {
                        slots.release();
                    }
                }
                return null;
            });
        }
        workers.invokeAll(tasks, deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        return List.copyOf(results);
    }

    private List<Summary> parse(byte[] body) throws IOException {
        var rows = json.readValue(body, Summary[].class);
        if (rows == null || rows.length > 25) throw new IOException("Invalid result list");
        Set<UUID> ids = new HashSet<>();
        for (Summary row : rows) {
            if (row == null || row.ripId == null || !ids.add(row.ripId) || row.fileName == null
                    || row.fileName.isBlank() || row.fileName.length() > 255 || row.fileSize < 0
                    || row.chunkSize <= 0 || row.chunkCount != Math.ceilDiv(row.fileSize, row.chunkSize)
                    || row.seederCount < 0) throw new IOException("Invalid tracker summary");
            String name = row.ripName;
            if (name != null && (name.isBlank() || name.codePointCount(0, name.length()) > 120
                    || name.codePoints().anyMatch(Character::isISOControl))) {
                throw new IOException("Invalid rip name");
            }
        }
        return List.of(rows);
    }

    public void close() {
        workers.shutdownNow();
        client.shutdownNow();
    }
}
