package forge.game.telemetry;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Bounded in-memory event journal; never writes hidden hands until the game has ended. */
final class TelemetryFile {
    private final Path directory;
    private final String id;
    private final boolean benchmarkExport;
    private final List<String> events = new ArrayList<>();
    private int characters;
    private long dropped;
    private long sequence;
    private static final int MAX_EVENTS = 100000;
    private static final int MAX_CHARS = 8 * 1024 * 1024;

    TelemetryFile(Path directory, String id) {
        this(directory, id, false);
    }

    TelemetryFile(Path directory, String id, boolean benchmarkExport) {
        this.directory = directory;
        this.id = id;
        this.benchmarkExport = benchmarkExport;
    }

    private String encodeEvent(Map<String, Object> event, long seq) {
        Map<String, Object> copy = new LinkedHashMap<>(event);
        copy.put("seq", seq);
        return json(copy);
    }

    void add(Map<String, Object> event) {
        long seq = ++sequence;
        if (events.size() >= MAX_EVENTS || characters >= MAX_CHARS) { dropped++; return; }
        String encoded = encodeEvent(event, seq);
        if (encoded.length() > MAX_CHARS - characters) { dropped++; return; }
        characters += encoded.length();
        events.add(encoded);
    }

    Path finish(Map<String, Object> outcome) throws IOException {
        return finish(outcome, null);
    }

    Path finish(Map<String, Object> outcome, Map<String, Object> standardLog) throws IOException {
        Files.createDirectories(directory);
        // The benchmark directory is app-specific external storage. ADB can read
        // group-readable files there, but the usual private (0600) temp file
        // retains its mode after the final move. Do not change ordinary journals.
        Path tmp = benchmarkExport
                ? Files.createTempFile(directory, ".telemetry-", ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-rw----")))
                : Files.createTempFile(directory, ".telemetry-", ".tmp");
        Path dest = directory.resolve("game-" + id + ".json");
        try {
            try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                w.write("{\"schema_version\":1,\"telemetry_revision\":2,\"game_id\":" + json(id)
                        + ",\"complete\":" + (dropped == 0) + ",\"dropped_events\":" + dropped
                        + (standardLog == null ? "" : ",\"standard_game_log\":" + json(standardLog))
                        + ",\"events\":[\n");
                for (String e : events) { w.write(e); w.write(",\n"); }
                w.write(encodeEvent(outcome, ++sequence));
                w.write("\n]}\n");
            }
            // Same-directory move; never replace another game's output.
            Files.move(tmp, dest);
            return dest;
        } finally { Files.deleteIfExists(tmp); }
    }

    static String json(Object o) {
        if (o == null) return "null";
        if (o instanceof Boolean || o instanceof Integer || o instanceof Long) return o.toString();
        if (o instanceof Map) {
            StringJoiner j = new StringJoiner(",", "{", "}");
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) j.add(json(e.getKey()) + ":" + json(e.getValue()));
            return j.toString();
        }
        if (o instanceof Iterable) {
            StringJoiner j = new StringJoiner(",", "[", "]");
            for (Object e : (Iterable<?>) o) j.add(json(e));
            return j.toString();
        }
        if (!(o instanceof String)) throw new IllegalArgumentException("Unsupported JSON value: " + o.getClass());
        StringBuilder b = new StringBuilder("\"");
        for (char c : ((String) o).toCharArray()) {
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                default:
                    if (c < 32 || Character.isSurrogate(c)) {
                        b.append("\\u");
                        String h = Integer.toHexString(c);
                        for (int i = h.length(); i < 4; i++) b.append('0');
                        b.append(h);
                    } else b.append(c);
            }
        }
        return b.append('"').toString();
    }
}
