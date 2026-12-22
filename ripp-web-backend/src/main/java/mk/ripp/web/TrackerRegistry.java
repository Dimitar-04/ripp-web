package mk.ripp.web;

import mk.ripp.net.PublicDns;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.*;

final class TrackerRegistry implements AutoCloseable {
    static final class Tracker {
        final String id;
        final URI url;
        boolean pinned;
        volatile Instant seen = Instant.EPOCH;
        volatile Instant retry = Instant.EPOCH;

        Tracker(String id, URI url) {
            this.id = id;
            this.url = url;
        }

        boolean available() {
            Instant now = Instant.now();
            return (pinned || seen.isAfter(now.minusSeconds(180))) && !retry.isAfter(now);
        }
    }

    private final Connection db;
    private final LinkedHashMap<URI, Tracker> enabled = new LinkedHashMap<>();

    TrackerRegistry(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        db = DriverManager.getConnection("jdbc:sqlite:" + file);
        try (var sql = db.createStatement()) {
            try (var legacy = sql.executeQuery("SELECT 1 FROM sqlite_master WHERE name='catalogue_rips'")) {
                if (legacy.next()) throw new IllegalArgumentException("Choose a fresh RIPP_WEB_DB_PATH for the registry");
            }
            sql.executeUpdate("CREATE TABLE IF NOT EXISTS registry (id TEXT PRIMARY KEY, url TEXT UNIQUE NOT NULL, enabled INTEGER NOT NULL DEFAULT 1)");
            try (var rows = sql.executeQuery("SELECT id,url FROM registry WHERE enabled=1")) {
                while (rows.next()) {
                    URI url = URI.create(rows.getString(2));
                    enabled.put(url, new Tracker(rows.getString(1), url));
                }
            }
        }
    }

    synchronized void pin(String address) throws SQLException {
        URI url = PublicDns.configuredTracker(URI.create(address));
        if (register(url) == null) return;
        Tracker tracker = enabled.get(url);
        tracker.pinned = true;
        enabled.putFirst(url, tracker);
    }

    synchronized String register(URI url) throws SQLException {
        Tracker tracker = enabled.get(url);
        if (tracker == null) {
            tracker = new Tracker(UUID.randomUUID().toString(), url);
            try (var insert = db.prepareStatement("INSERT INTO registry(id,url) VALUES (?,?) ON CONFLICT(url) DO NOTHING")) {
                insert.setString(1, tracker.id);
                insert.setString(2, url.toASCIIString());
                if (insert.executeUpdate() == 0) return null; // Disabled in the registry.
            }
            enabled.put(url, tracker);
        }
        tracker.seen = Instant.now();
        return tracker.id;
    }

    synchronized List<Tracker> all() {
        return List.copyOf(enabled.values());
    }

    public synchronized void close() throws SQLException {
        db.close();
    }
}
