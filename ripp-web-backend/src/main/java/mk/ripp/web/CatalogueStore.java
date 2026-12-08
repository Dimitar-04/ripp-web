package mk.ripp.web;

import org.sqlite.Function;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;

final class CatalogueStore {
    private static final int INVALID_LIMIT = 5;
    private static final int SUSPENSION_SECONDS = 300;

    private final String url;
    private final Properties connectionOptions;

    CatalogueStore(Path databasePath) throws IOException, SQLException {
        Files.createDirectories(databasePath.getParent());
        url = "jdbc:sqlite:" + databasePath;
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setBusyTimeout(5000);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        connectionOptions = config.toProperties();
        try (var connection = open(); var statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS trackers (
                        tracker_id       TEXT PRIMARY KEY,
                        base_url         TEXT NOT NULL,
                        invalid_count    INTEGER NOT NULL DEFAULT 0,
                        suspended_until  INTEGER NOT NULL DEFAULT 0
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS pending_trackers (
                        tracker_id TEXT PRIMARY KEY NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS catalogue_rips (
                        tracker_id    TEXT NOT NULL REFERENCES trackers(tracker_id),
                        rip_id        TEXT NOT NULL,
                        file_name     TEXT NOT NULL,
                        file_size     INTEGER NOT NULL,
                        chunk_size    INTEGER NOT NULL,
                        chunk_count   INTEGER NOT NULL,
                        chunk_hashes  BLOB NOT NULL,
                        PRIMARY KEY (tracker_id, rip_id)
                    )
                    """);
        }
    }

    List<Rip> list(String query) throws SQLException {
        String sql = """
                SELECT tracker_id, rip_id, file_name, file_size, chunk_size, chunk_count
                FROM catalogue_rips
                WHERE ? = '' OR rip_id = ? OR instr(unicode_lower(file_name), ?) > 0
                ORDER BY rowid DESC
                """;
        String normalized = query.toLowerCase(Locale.ROOT);
        try (var connection = open()) {
            // SQLite's built-in lower() only covers ASCII.
            Function.create(connection, "unicode_lower", new Function() {
                @Override
                protected void xFunc() throws SQLException {
                    result(value_text(0).toLowerCase(Locale.ROOT));
                }
            }, 1, Function.FLAG_DETERMINISTIC);
            try (var statement = connection.prepareStatement(sql)) {
                statement.setString(1, normalized);
                statement.setString(2, normalized);
                statement.setString(3, normalized);
                try (var rows = statement.executeQuery()) {
                    List<Rip> rips = new ArrayList<>();
                    while (rows.next()) {
                        rips.add(readRip(rows));
                    }
                    return rips;
                }
            }
        }
    }

    Optional<Rip> details(String trackerId, UUID ripId) throws SQLException {
        String sql = """
                SELECT tracker_id, rip_id, file_name, file_size, chunk_size, chunk_count
                FROM catalogue_rips
                WHERE tracker_id = ? AND rip_id = ?
                """;
        try (var connection = open(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, trackerId);
            statement.setString(2, ripId.toString());
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(readRip(rows)) : Optional.empty();
            }
        }
    }

    Optional<URI> trackerUrl(String trackerId, UUID ripId) throws SQLException {
        String sql = """
                SELECT trackers.base_url
                FROM catalogue_rips
                JOIN trackers USING (tracker_id)
                WHERE catalogue_rips.tracker_id = ? AND rip_id = ?
                """;
        try (var connection = open(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, trackerId);
            statement.setString(2, ripId.toString());
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(URI.create(rows.getString(1))) : Optional.empty();
            }
        }
    }

    private static Rip readRip(ResultSet rows) throws SQLException {
        return new Rip(rows.getString("tracker_id"), UUID.fromString(rows.getString("rip_id")),
                rows.getString("file_name"), rows.getLong("file_size"), rows.getInt("chunk_size"),
                rows.getInt("chunk_count"));
    }

    void recordUnconfiguredTracker(String trackerId) throws SQLException {
        String sql = """
                INSERT INTO pending_trackers (tracker_id)
                SELECT ? WHERE NOT EXISTS (SELECT 1 FROM trackers WHERE tracker_id = ?)
                ON CONFLICT (tracker_id) DO NOTHING
                """;
        try (var connection = open(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, trackerId);
            statement.setString(2, trackerId);
            statement.executeUpdate();
        }
    }

    void register(String trackerId, URI baseUrl) throws SQLException {
        String sql = """
                INSERT INTO trackers (tracker_id, base_url) VALUES (?, ?)
                ON CONFLICT (tracker_id) DO UPDATE SET base_url = excluded.base_url
                """;
        try (var connection = open()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement(sql);
                 var clearPending = connection.prepareStatement("DELETE FROM pending_trackers WHERE tracker_id = ?")) {
                statement.setString(1, trackerId);
                statement.setString(2, baseUrl.toASCIIString());
                statement.executeUpdate();
                clearPending.setString(1, trackerId);
                clearPending.executeUpdate();
                connection.commit();
            }
        }
    }

    Submission submit(String trackerId, RipEvent event, long now) throws SQLException {
        try (var connection = open()) {
            connection.setAutoCommit(false);
            try {
                Submission result = process(connection, trackerId, event, now);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    private Submission process(Connection connection, String trackerId, RipEvent event, long now) throws SQLException {
        TrackerState state = trackerState(connection, trackerId);
        if (state == null) {
            return new Submission(Status.UNREGISTERED, 0);
        }
        if (state.suspendedUntil() > now) {
            return new Submission(Status.SUSPENDED, state.suspendedUntil() - now);
        }

        Status outcome = event == null ? Status.INVALID : saveRip(connection, trackerId, event);
        if (outcome == Status.CREATED || outcome == Status.DUPLICATE) {
            if (state.invalidCount() != 0 || state.suspendedUntil() != 0) {
                setTrackerState(connection, trackerId, 0, 0);
            }
            return new Submission(outcome, 0);
        }

        int invalidCount = state.invalidCount() + 1;
        if (invalidCount >= INVALID_LIMIT) {
            setTrackerState(connection, trackerId, 0, now + SUSPENSION_SECONDS);
            return new Submission(Status.SUSPENDED, SUSPENSION_SECONDS);
        }
        setTrackerState(connection, trackerId, invalidCount, 0);
        return new Submission(outcome, 0);
    }

    private static TrackerState trackerState(Connection connection, String trackerId) throws SQLException {
        String sql = "SELECT invalid_count, suspended_until FROM trackers WHERE tracker_id = ?";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, trackerId);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? new TrackerState(rows.getInt(1), rows.getLong(2)) : null;
            }
        }
    }

    private static void setTrackerState(Connection connection, String trackerId, int invalidCount, long suspendedUntil)
            throws SQLException {
        String sql = "UPDATE trackers SET invalid_count = ?, suspended_until = ? WHERE tracker_id = ?";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setInt(1, invalidCount);
            statement.setLong(2, suspendedUntil);
            statement.setString(3, trackerId);
            statement.executeUpdate();
        }
    }

    private static Status saveRip(Connection connection, String trackerId, RipEvent event) throws SQLException {
        String insert = """
                INSERT INTO catalogue_rips (tracker_id, rip_id, file_name, file_size, chunk_size, chunk_count, chunk_hashes)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tracker_id, rip_id) DO NOTHING
                """;
        try (var statement = connection.prepareStatement(insert)) {
            statement.setString(1, trackerId);
            statement.setString(2, event.ripId().toString());
            statement.setString(3, event.fileName());
            statement.setLong(4, event.fileSize());
            statement.setInt(5, event.chunkSize());
            statement.setInt(6, event.chunkCount());
            statement.setBytes(7, event.chunkHashes());
            if (statement.executeUpdate() == 1) {
                return Status.CREATED;
            }
        }
        return sameMetadata(connection, trackerId, event) ? Status.DUPLICATE : Status.CONFLICT;
    }

    private static boolean sameMetadata(Connection connection, String trackerId, RipEvent event) throws SQLException {
        String sql = """
                SELECT file_name, file_size, chunk_size, chunk_count, chunk_hashes
                FROM catalogue_rips WHERE tracker_id = ? AND rip_id = ?
                """;
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, trackerId);
            statement.setString(2, event.ripId().toString());
            try (var rows = statement.executeQuery()) {
                return rows.next()
                        && event.fileName().equals(rows.getString("file_name"))
                        && event.fileSize() == rows.getLong("file_size")
                        && event.chunkSize() == rows.getInt("chunk_size")
                        && event.chunkCount() == rows.getInt("chunk_count")
                        && Arrays.equals(event.chunkHashes(), rows.getBytes("chunk_hashes"));
            }
        }
    }

    private Connection open() throws SQLException {
        return DriverManager.getConnection(url, connectionOptions);
    }

    enum Status { CREATED, DUPLICATE, INVALID, CONFLICT, UNREGISTERED, SUSPENDED }

    record Submission(Status status, long retryAfter) {}

    record Rip(String trackerId, UUID ripId, String fileName, long fileSize, int chunkSize, int chunkCount) {}

    private record TrackerState(int invalidCount, long suspendedUntil) {}
}
