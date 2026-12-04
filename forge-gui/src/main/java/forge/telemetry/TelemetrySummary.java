package forge.telemetry;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import forge.game.telemetry.TelemetryStorage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Read only start/end events, skipping large draw histories without building a whole JSON tree. */
public final class TelemetrySummary {
    private TelemetrySummary() { }
    public static String describe(TelemetryStorage store, String name) throws IOException {
        StringBuilder start = new StringBuilder(), end = new StringBuilder();
        String completeness = "unknown"; int starts = 0;
        try (JsonReader r = new JsonReader(new InputStreamReader(store.open(name), StandardCharsets.UTF_8))) {
            r.beginObject();
            while (r.hasNext()) {
                switch (r.nextName()) {
                    case "complete": completeness = r.nextBoolean() ? "Complete" : "Truncated (some events dropped)"; break;
                    case "events":
                        r.beginArray();
                        while (r.hasNext()) {
                            // Each journal event is a small object; retain only the first/last summaries.
                            JsonObject e = JsonParser.parseReader(r).getAsJsonObject();
                            String type = val(e, "event");
                            if (type.equals("game_start")) {
                                starts++; start.setLength(0);
                                start.append(val(e,"format")).append(" | ").append(val(e,"utc")).append('\n');
                                if (e.has("players")) for (JsonElement x : e.getAsJsonArray("players")) {
                                    JsonObject p = x.getAsJsonObject();
                                    start.append(val(p,"player")).append(": ").append(val(p,"deck"));
                                    if (p.has("commanders")) for (JsonElement c : p.getAsJsonArray("commanders")) start.append(" | ").append(val(c.getAsJsonObject(),"name"));
                                    start.append('\n');
                                }
                            } else if (type.equals("game_end")) {
                                end.setLength(0); end.append("Turn ").append(val(e,"turn")).append(" | ").append(val(e,"reason")).append('\n');
                                if ("true".equals(val(e,"draw"))) end.append("Draw\n");
                                if (e.has("players")) for (JsonElement x : e.getAsJsonArray("players")) {
                                    JsonObject p = x.getAsJsonObject();
                                    end.append(val(p,"player")).append(": ").append("true".equals(val(p,"won")) ? "Winner, " : "").append(val(p,"life")).append(" life\n");
                                }
                            }
                        }
                        r.endArray(); break;
                    default: r.skipValue();
                }
            }
            r.endObject();
        } catch (RuntimeException e) { throw new IOException("Unable to read summary; original recording can still be exported", e); }
        return name + "\n" + completeness + (starts > 1 ? " | restarted game (last segment shown)" : "") + "\n\n" + start + "\n" + (end.length() == 0 ? "No game-end event found" : end);
    }
    private static String val(JsonObject object, String key) {
        JsonElement e = object.get(key);
        if (e == null || !e.isJsonPrimitive()) return "?";
        String s = e.getAsString(); return s.length() > 300 ? s.substring(0,300) + "…" : s;
    }
}
