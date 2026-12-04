package forge.game.telemetry;

import forge.StaticData;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameOutcome;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.util.ForkBuildInfo;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.*;

/** Offline playtesting only. Each real game owns its recorder; AI snapshots do not share it. */
public final class ForkTelemetry {
    private static volatile File sessionDirectory;
    private TelemetryFile record;
    private int segment;

    /** Called once after the GUI profile has been initialized. Default is off. */
    public static synchronized void configure(File userDir) {
        try {
            TelemetryStorage store = new TelemetryStorage(userDir);
            sessionDirectory = store.enabled() ? store.directory().toFile() : null;
        } catch (RuntimeException e) {
            sessionDirectory = null;
            System.err.println("Forge Dev telemetry preference unavailable: " + e);
        }
    }

    public static synchronized void setPersistentEnabled(File userDir, boolean enabled) throws IOException {
        TelemetryStorage store = new TelemetryStorage(userDir);
        store.setEnabled(enabled);
        sessionDirectory = enabled ? store.directory().toFile() : null;
    }

    /** Compatibility for previous menu callers. New manager uses explicit enabled state. */
    public static synchronized String toggle(File userDir) {
        try {
            boolean enable = !new TelemetryStorage(userDir).enabled();
            setPersistentEnabled(userDir, enable);
            return enable ? "Offline telemetry enabled (remembered)." : "Telemetry disabled for new games.";
        } catch (IOException | RuntimeException e) { return "Unable to save telemetry preference: " + e; }
    }

    private static File destination() {
        String override = System.getProperty("forge.telemetry.dir", "").trim();
        return override.isEmpty() ? sessionDirectory : new File(override);
    }

    public synchronized void start(Game game, Player first) {
        try {
            if (game.getMaingame() != null || game.isSimulationCopy()) return;
            if (record == null) {
                File dir = destination();
                if (dir == null) return;
                record = new TelemetryFile(dir.toPath(), UUID.randomUUID().toString());
            }
            segment++;
            List<Object> players = new ArrayList<>();
            for (Player p : game.getRegisteredPlayers()) {
                Map<String, Object> data = player(p);
                data.put("commanders", cards(p.getCommanders()));
                data.put("deck", p.getRegisteredPlayer().getDeck().getName());
                players.add(data);
            }
            record.add(fields("event", "game_start", "segment", segment,
                    "build", ForkBuildInfo.getDetails(), "format", String.valueOf(game.getRules().getGameType()),
                    "first_player_id", first.getId(), "filtered_hands", StaticData.instance().getFilteredHandsEnabled(),
                    "players", players, "utc", Instant.now().toString()));
        } catch (RuntimeException e) { fail(e); }
    }

    public synchronized void hand(String type, Player p) {
        if (record == null) return;
        try {
            Map<String, Object> event = base(type, p);
            event.put("cards", cards(p.getCardsIn(ZoneType.Hand)));
            record.add(event);
        } catch (RuntimeException e) { fail(e); }
    }

    public synchronized void decision(Player p, boolean keep, int previousMulligans, boolean firstFree) {
        if (record == null) return;
        try {
            Map<String, Object> event = base("mulligan_decision", p);
            event.put("keep", keep);
            event.put("previous_mulligans", previousMulligans);
            event.put("first_mulligan_free", firstFree);
            record.add(event);
        } catch (RuntimeException e) { fail(e); }
    }

    public synchronized void draw(Player p, Card c, boolean normalDraw) {
        if (record == null) return;
        try {
            Map<String, Object> event = base(normalDraw ? "draw" : "setup_draw", p);
            event.put("card", card(c));
            event.put("destination", String.valueOf(c.getZone() == null ? null : c.getZone().getZoneType()));
            record.add(event);
        } catch (RuntimeException e) { fail(e); }
    }

    public synchronized void finish(Game game, GameEndReason reason, GameOutcome outcome) {
        if (record == null) return;
        try {
            List<Object> players = new ArrayList<>();
            for (Player p : game.getRegisteredPlayers()) {
                Map<String, Object> data = player(p);
                data.put("won", p.getOutcome() != null && p.getOutcome().hasWon());
                data.put("life", p.getLife());
                players.add(data);
            }
            record.finish(fields("event", "game_end", "segment", segment, "reason", String.valueOf(reason),
                    "draw", outcome.isDraw(), "turn", game.getPhaseHandler().getTurn(),
                    "players", players, "utc", Instant.now().toString()));
        } catch (IOException | RuntimeException e) { fail(e); }
        finally { record = null; }
    }

    private Map<String, Object> base(String type, Player p) {
        Map<String, Object> data = player(p);
        data.put("event", type);
        data.put("segment", segment);
        data.put("turn", p.getGame().getPhaseHandler().getTurn());
        data.put("phase", String.valueOf(p.getGame().getPhaseHandler().getPhase()));
        Player active = p.getGame().getPhaseHandler().getPlayerTurn();
        data.put("active_player_id", active == null ? null : active.getId());
        return data;
    }

    private static Map<String, Object> player(Player p) {
        return fields("player_id", p.getId(), "player", p.getName());
    }

    private static List<Object> cards(Iterable<Card> input) {
        List<Object> result = new ArrayList<>();
        for (Card c : input) result.add(card(c));
        return result;
    }

    private static Map<String, Object> card(Card c) {
        return fields("id", c.getId(), "name", c.getName(), "land", c.isLand());
    }

    static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }

    private void fail(Exception e) {
        record = null; // Telemetry failure must not stop the game.
        System.err.println("Forge Dev telemetry disabled for this game: " + e);
    }
}
