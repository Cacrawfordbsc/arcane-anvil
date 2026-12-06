package forge.game.telemetry;

import org.testng.annotations.Test;
import java.nio.file.*;
import java.util.*;
import static org.testng.Assert.*;

/** Tests the actual journal writer; engine-hook integration requires gameplay tests. */
public class TelemetryLifecycleShould {
    @Test public void sequencesAreOrderedAndInputMapsUnchanged() throws Exception {
        Path dir = Files.createTempDirectory("forge-lifecycle");
        try {
            TelemetryFile log = new TelemetryFile(dir, "test");
            Map<String, Object> start = new LinkedHashMap<>();
            start.put("event", "turn_start");
            start.put("phase", null);
            start.put("personal_turn", 1);
            log.add(start);
            assertFalse(start.containsKey("seq"));
            log.add(Map.of("event", "land_played", "card", Map.of("id", 9, "object_timestamp", 21L)));
            Path file = log.finish(Map.of("event", "game_end"));
            String text = Files.readString(file);
            assertTrue(text.contains("\"schema_version\":1"));
            assertTrue(text.contains("\"telemetry_revision\":2"));
            assertTrue(text.contains("\"phase\":null"));
            assertTrue(text.contains("\"object_timestamp\":21"));
            assertTrue(text.indexOf("\"seq\":1}") < text.indexOf("\"seq\":2}"));
            assertTrue(text.indexOf("\"seq\":2}") < text.indexOf("\"seq\":3}"));
            assertTrue(text.contains("\"seq\":3}"));
            Files.delete(file);
        } finally { Files.deleteIfExists(dir); }
    }
    @Test public void droppedEventsLeaveSequenceGapAndFinalOutcome() throws Exception {
        Path dir = Files.createTempDirectory("forge-lifecycle-gap");
        try {
            TelemetryFile log = new TelemetryFile(dir, "gap");
            log.add(Map.of("event", "game_start"));
            log.add(Map.of("event", "zone_change", "oversize", "x".repeat(8 * 1024 * 1024)));
            log.add(Map.of("event", "game_end_hand", "cards", List.of()));
            Path file = log.finish(Map.of("event", "game_end"));
            String text = Files.readString(file);
            assertTrue(text.contains("\"dropped_events\":1"));
            assertTrue(text.contains("\"complete\":false"));
            assertTrue(text.contains("\"seq\":1}"));
            assertFalse(text.contains("\"seq\":2}"));
            assertTrue(text.contains("\"seq\":3}"));
            assertTrue(text.contains("\"seq\":4}"));
            Files.delete(file);
        } finally { Files.deleteIfExists(dir); }
    }
}
