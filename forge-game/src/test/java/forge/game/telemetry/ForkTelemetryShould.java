package forge.game.telemetry;

import org.testng.annotations.Test;
import java.nio.file.*;
import java.util.*;
import static org.testng.Assert.*;

public class ForkTelemetryShould {
    @Test public void escapeCardNames() {
        assertEquals(TelemetryFile.json("A\"B\\C\n\u0001"), "\"A\\\"B\\\\C\\u000a\\u0001\"");
    }
    @Test public void noFileUntilFinished() throws Exception {
        Path dir = Files.createTempDirectory("forge-telemetry-test");
        try {
            TelemetryFile log = new TelemetryFile(dir, "test");
            log.add(Map.of("event", "opening_hand", "cards", List.of("Plains", "Soul Warden")));
            try (var files = Files.list(dir)) { assertEquals(files.count(), 0L); }
            Path result = log.finish(Map.of("event", "game_end", "draw", false));
            String text = Files.readString(result);
            assertTrue(text.contains("Soul Warden"));
            assertTrue(text.contains("\"complete\":true"));
            assertTrue(text.contains("game_end"));
            Files.delete(result);
        } finally { Files.deleteIfExists(dir); }
    }
    @Test public void recordsTruncation() throws Exception {
        Path dir = Files.createTempDirectory("forge-telemetry-test");
        try {
            TelemetryFile log = new TelemetryFile(dir, "test");
            for (int i = 0; i <= 100000; i++) log.add(Map.of("event", "draw"));
            Path result = log.finish(Map.of("event", "game_end"));
            String text = Files.readString(result);
            assertTrue(text.contains("\"complete\":false"));
            assertTrue(text.contains("\"dropped_events\":1"));
            Files.delete(result);
        } finally { Files.deleteIfExists(dir); }
    }
}
