package forge.game.telemetry;

import org.testng.annotations.Test;
import java.nio.file.*;
import java.util.Map;
import static org.testng.Assert.*;

public class TelemetryCorrectionShould {
    @Test public void embeddedStandardLogPreservesEscapingAndSequence() throws Exception {
        Path dir = Files.createTempDirectory("forge-log-export");
        try {
            TelemetryFile file = new TelemetryFile(dir, "logtest");
            file.add(Map.of("event", "game_start"));
            String log = "Match Result: Carl: 1\nMana: Lotus \"test\" \\ sample\n";
            Path saved = file.finish(Map.of("event", "game_end"), Map.of(
                    "complete", true, "text", log, "entry_count", 2,
                    "captured_entries", 2, "order", "newest_first"));
            String json = Files.readString(saved);
            assertTrue(json.contains("\"standard_game_log\":{"));
            assertTrue(json.contains(TelemetryFile.json(log)));
            assertTrue(json.contains("\"seq\":1"));
            assertTrue(json.contains("\"seq\":2"));
            assertTrue(json.contains("\"dropped_events\":0"));
            Files.delete(saved);
        } finally { Files.deleteIfExists(dir); }
    }
}
