package mk.ripp.config;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class DemoEnvironment {
    private static final String FILE_NAME = "ripp-demo.env";
    private static final Pattern NAME = Pattern.compile("RIPP_[A-Z0-9_]+");

    private DemoEnvironment() {}

    public static Map<String, String> load(String... relativePathKeys) {
        Map<String, String> values = new HashMap<>(System.getenv());
        Path file = find(Path.of("").toAbsolutePath());
        if (file == null) {
            file = findFromApplication();
        }
        if (file == null) {
            return values;
        }

        var pathKeys = Set.of(relativePathKeys);
        try (var reader = Files.newBufferedReader(file)) {
            int lineNumber = 0;
            for (String line; (line = reader.readLine()) != null; ) {
                lineNumber++;
                String entry = (lineNumber == 1 ? line.replaceFirst("^\uFEFF", "") : line).strip();
                if (entry.isEmpty() || entry.startsWith("#")) {
                    continue;
                }
                int equals = entry.indexOf('=');
                if (equals < 1) {
                    throw new IllegalArgumentException("Expected NAME=value at " + file + ":" + lineNumber);
                }
                String name = entry.substring(0, equals).strip();
                if (!NAME.matcher(name).matches()) {
                    continue;
                }
                String value = entry.substring(equals + 1).strip();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                if (pathKeys.contains(name) && !value.isBlank()) {
                    value = file.getParent().resolve(value).normalize().toString();
                }
                values.put(name, value);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not read " + file, e);
        }
        return values;
    }

    private static Path find(Path directory) {
        for (Path parent = directory; parent != null; parent = parent.getParent()) {
            Path file = parent.resolve(FILE_NAME);
            if (!Files.notExists(file)) {
                return file;
            }
        }
        return null;
    }

    private static Path findFromApplication() {
        var source = DemoEnvironment.class.getProtectionDomain().getCodeSource();
        if (source == null || !"file".equals(source.getLocation().getProtocol())) {
            return null;
        }
        try {
            Path path = Path.of(source.getLocation().toURI());
            return find(Files.isDirectory(path) ? path : path.getParent());
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Could not locate the application directory", e);
        }
    }
}
