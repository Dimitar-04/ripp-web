package mk.ripp.web;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

record Settings(
        int port,
        Path databasePath,
        Path frontendPath,
        String trackerId,
        URI trackerBaseUrl,
        String registrationToken,
        String signingKey
) {
    static Settings fromEnvironment(Map<String, String> env) {
        int port = parsePort(env.getOrDefault("RIPP_WEB_PORT", "7080"));
        Path database = Path.of(env.getOrDefault("RIPP_WEB_DB_PATH", "data/ripp-web.db")).toAbsolutePath();
        Path frontend = frontendPath(env.get("RIPP_WEB_FRONTEND_DIR"));
        String trackerId = env.getOrDefault("RIPP_WEB_TRACKER_ID", "");
        if (!trackerId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("RIPP_WEB_TRACKER_ID must contain 1 to 64 letters, digits, underscores or hyphens");
        }
        URI trackerUrl = parseTrackerUrl(env.getOrDefault("RIPP_WEB_TRACKER_BASE_URL", ""));
        String token = env.getOrDefault("RIPP_WEB_TRACKER_REGISTRATION_TOKEN", "");
        if (!token.matches("[A-Za-z0-9._~-]{32,}")) {
            throw new IllegalArgumentException("RIPP_WEB_TRACKER_REGISTRATION_TOKEN must be at least 32 URL-safe characters");
        }
        String key = env.getOrDefault("RIPP_WEB_TRACKER_SIGNING_KEY", "");
        if (key.isBlank() || key.getBytes(StandardCharsets.UTF_8).length < 32 || key.equals(token)) {
            throw new IllegalArgumentException("RIPP_WEB_TRACKER_SIGNING_KEY must be at least 32 UTF-8 bytes and differ from the registration token");
        }
        return new Settings(port, database, frontend, trackerId, trackerUrl, token, key);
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
            URI url = URI.create(value);
            if (("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                    && url.getHost() != null && url.getPort() != 0 && url.getPort() <= 65535
                    && url.getUserInfo() == null && url.getQuery() == null && url.getFragment() == null) {
                return url;
            }
        } catch (IllegalArgumentException ignored) {
            // Avoid including the configured value in startup errors.
        }
        throw new IllegalArgumentException("RIPP_WEB_TRACKER_BASE_URL must be an absolute HTTP(S) URL without credentials, query or fragment");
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
}
