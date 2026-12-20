package mk.ripp.web;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

record Settings(int port, Path databasePath, Path frontendPath, Path windowsPackage, String demoHost) {
    static Settings fromEnvironment(Map<String, String> env) {
        int port = parsePort(env.getOrDefault("RIPP_WEB_PORT", "7080"));
        Path database = Path.of(env.getOrDefault("RIPP_WEB_DB_PATH", "data/registry.db")).toAbsolutePath();
        String demoHost = env.get("RIPP_WEB_DEMO_HOST");
        return new Settings(port, database, frontendPath(env.get("RIPP_WEB_FRONTEND_DIR")),
                windowsPackage(env.get("RIPP_WEB_WINDOWS_PACKAGE")), demoHost);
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
}
