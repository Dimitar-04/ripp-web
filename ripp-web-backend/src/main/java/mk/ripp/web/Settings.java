package mk.ripp.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

record Settings(
        int port,
        Path databasePath,
        Path frontendPath,
        Path windowsPackage,
        Map<String, Tracker> trackers
) {
    private static final List<String> SINGLE_TRACKER_VARIABLES = List.of(
            "RIPP_WEB_TRACKER_ID", "RIPP_WEB_TRACKER_BASE_URL", "RIPP_WEB_TRACKER_SIGNING_KEY");

    static Settings fromEnvironment(Map<String, String> env) {
        int port = parsePort(env.getOrDefault("RIPP_WEB_PORT", "7080"));
        Path database = Path.of(env.getOrDefault("RIPP_WEB_DB_PATH", "data/ripp-web.db")).toAbsolutePath();
        Path frontend = frontendPath(env.get("RIPP_WEB_FRONTEND_DIR"));
        String trackersFile = env.get("RIPP_WEB_TRACKERS_FILE");
        Map<String, Tracker> trackers;
        if (trackersFile == null) {
            trackers = Map.of();
            if (SINGLE_TRACKER_VARIABLES.stream().anyMatch(env::containsKey)) {
                Tracker tracker = validateTracker(new TrackerInput(env.get("RIPP_WEB_TRACKER_ID"),
                        env.get("RIPP_WEB_TRACKER_BASE_URL"), env.get("RIPP_WEB_TRACKER_SIGNING_KEY")));
                trackers = Map.of(tracker.id(), tracker);
            }
        } else {
            if (trackersFile.isBlank() || SINGLE_TRACKER_VARIABLES.stream().anyMatch(env::containsKey)) {
                throw new IllegalArgumentException("Set RIPP_WEB_TRACKERS_FILE to a file path and unset the single-tracker variables");
            }
            trackers = loadTrackers(Path.of(trackersFile));
        }
        return new Settings(port, database, frontend, windowsPackage(env.get("RIPP_WEB_WINDOWS_PACKAGE")), trackers);
    }

    private static Map<String, Tracker> loadTrackers(Path file) {
        List<TrackerInput> entries;
        try (var input = Files.newInputStream(file)) {
            entries = JsonMapper.builder()
                    .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build()
                    .readerFor(new TypeReference<List<TrackerInput>>() {})
                    .readValue(input);
        } catch (IOException e) {
            // The parser error can contain part of a credential.
            throw new IllegalArgumentException("RIPP_WEB_TRACKERS_FILE must be a readable JSON array of tracker configurations");
        }
        if (entries == null) {
            throw new IllegalArgumentException("RIPP_WEB_TRACKERS_FILE must contain a JSON array");
        }
        Map<String, Tracker> trackers = new LinkedHashMap<>();
        Set<String> signingKeys = new HashSet<>();
        for (TrackerInput entry : entries) {
            Tracker tracker = validateTracker(entry);
            if (trackers.putIfAbsent(tracker.id(), tracker) != null) {
                throw new IllegalArgumentException("Tracker IDs must be unique");
            }
            if (!signingKeys.add(tracker.signingKey())) {
                throw new IllegalArgumentException("Each tracker must have its own signing key");
            }
        }
        return Map.copyOf(trackers);
    }

    private static Tracker validateTracker(TrackerInput input) {
        if (input == null || !validTrackerId(input.id())) {
            throw new IllegalArgumentException("Tracker ID must contain 1 to 64 letters, digits, underscores or hyphens");
        }
        URI url = parseTrackerUrl(input.baseUrl());
        String key = input.signingKey();
        if (key == null || key.isBlank() || key.getBytes(StandardCharsets.UTF_8).length < 32
                || !StandardCharsets.UTF_8.newEncoder().canEncode(key)) {
            throw new IllegalArgumentException("Tracker signing key must be at least 32 UTF-8 bytes");
        }
        return new Tracker(input.id(), url, key);
    }

    static boolean validTrackerId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,64}");
    }

    private static int parsePort(String value) {
        try {
            int port = Integer.parseInt(value);
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
            // Report the setting name and accepted range below.
        }
        throw new IllegalArgumentException("RIPP_WEB_PORT must be between 1 and 65535");
    }

    private static URI parseTrackerUrl(String value) {
        try {
            URI url = URI.create(value == null ? "" : value);
            if (("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                    && url.getHost() != null && url.getPort() != 0 && url.getPort() <= 65535
                    && url.getUserInfo() == null && url.getQuery() == null && url.getFragment() == null) {
                return url;
            }
        } catch (IllegalArgumentException ignored) {
            // Avoid including the configured value in startup errors.
        }
        throw new IllegalArgumentException("Tracker base URL must be an absolute HTTP(S) URL without credentials, query or fragment");
    }

    private static Path frontendPath(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Path frontend = Path.of(value).toAbsolutePath();
        if (!Files.isRegularFile(frontend.resolve("index.html"))) {
            throw new IllegalArgumentException("RIPP_WEB_FRONTEND_DIR must point to the frontend public directory");
        }
        return frontend;
    }

    private static Path windowsPackage(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Path file = Path.of(value).toAbsolutePath();
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new IllegalArgumentException("RIPP_WEB_WINDOWS_PACKAGE must point to the readable RIPP Windows ZIP");
        }
        return file;
    }

    record Tracker(String id, URI baseUrl, String signingKey) {}

    @JsonIgnoreProperties("registrationToken")
    private record TrackerInput(String id, String baseUrl, String signingKey) {}
}
