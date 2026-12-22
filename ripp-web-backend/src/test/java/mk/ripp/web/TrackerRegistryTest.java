package mk.ripp.web;

import mk.ripp.net.PublicDns;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class TrackerRegistryTest {
    @TempDir Path folder;
    private final URI address = URI.create("https://tracker.example/");

    @Test void configuredTrackerUsesCooldownWithoutRefresh() throws Exception {
        String url = "http://34.118.24.236:7070";
        assertThrows(IllegalArgumentException.class, () -> PublicDns.tracker(URI.create(url), null));
        assertThrows(IllegalArgumentException.class, () -> PublicDns.configuredTracker(URI.create("http://127.0.0.1")));
        try (var registry = new TrackerRegistry(folder.resolve("registry.db"))) {
            registry.register(address);
            registry.pin(url);
            var tracker = registry.all().getFirst();
            assertEquals(URI.create(url + "/"), tracker.url);
            tracker.seen = Instant.EPOCH;
            assertTrue(tracker.available());
            tracker.retry = Instant.now().plusSeconds(30);
            assertFalse(tracker.available());
        }
    }

    @Test void restartPreservesIdentityButWaitsForRefresh() throws Exception {
        Path file = folder.resolve("registry.db");
        String id;
        try (var registry = new TrackerRegistry(file)) {
            id = registry.register(address);
            assertEquals(id, registry.register(address));
            assertEquals(1, registry.all().size());
            assertTrue(registry.all().getFirst().available());
        }
        try (var registry = new TrackerRegistry(file)) {
            var tracker = registry.all().getFirst();
            assertEquals(id, tracker.id);
            assertFalse(tracker.available());
            assertEquals(id, registry.register(address));
            assertTrue(tracker.available());
        }
    }

    @Test void expiryAndSearchCooldownAreIndependent() throws Exception {
        try (var registry = new TrackerRegistry(folder.resolve("registry.db"))) {
            registry.register(address);
            var tracker = registry.all().getFirst();
            tracker.seen = Instant.now().minusSeconds(170);
            assertTrue(tracker.available());
            tracker.seen = Instant.now().minusSeconds(181);
            assertFalse(tracker.available());
            tracker.retry = Instant.now().plusSeconds(30);
            registry.register(address);
            assertFalse(tracker.available());
            tracker.retry = Instant.now().minusSeconds(1);
            assertTrue(tracker.available());
        }
    }

    @Test void registrationCannotReenableDisabledTracker() throws Exception {
        Path file = folder.resolve("registry.db");
        try (var registry = new TrackerRegistry(file)) {
            registry.register(address);
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file);
             var statement = db.createStatement()) {
            statement.executeUpdate("UPDATE registry SET enabled=0");
        }
        try (var registry = new TrackerRegistry(file)) {
            assertNull(registry.register(address));
            assertTrue(registry.all().isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1/", "https://127.0.0.1/", "https://192.168.0.1/",
            "https://[::1]/", "https://169.254.169.254/", "https://10.0.0.1/", "https://[fc00::1]/"})
    void publicModeRejectsNonPublicDestinations(String url) {
        assertThrows(IllegalArgumentException.class, () -> PublicDns.tracker(URI.create(url), null));
    }

    @Test void demoModeIsLimitedToTheConfiguredHost() {
        assertEquals(URI.create("http://127.0.0.1:7070/"),
                PublicDns.tracker(URI.create("http://127.0.0.1:7070"), "127.0.0.1"));
        assertThrows(IllegalArgumentException.class, () ->
                PublicDns.tracker(URI.create("http://127.0.0.2/"), "127.0.0.1"));
    }
}
