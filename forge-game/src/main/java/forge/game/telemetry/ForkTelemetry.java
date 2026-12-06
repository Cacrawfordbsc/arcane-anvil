package forge.game.telemetry;

import forge.StaticData;
import forge.game.Game;
import forge.game.GameType;
import forge.game.GameEndReason;
import forge.game.GameOutcome;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.util.ForkBuildInfo;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.*;

/** Offline playtesting only. Each real game owns its recorder; AI snapshots do not share it. */
public final class ForkTelemetry {
    private static volatile File sessionDirectory;
    private static volatile boolean testSession;
    private static volatile File testSessionDirectory;

    /** Process-local benchmark override. Null means off; does not change saved preferences. */
    public static synchronized void configureTestSession(File directory) {
        testSessionDirectory = directory;
        testSession = true;
    }
    private TelemetryFile record;
    private int segment;
    private long nextCastAttempt;
    private final List<CastAttempt> activeCastAttempts = new ArrayList<>();
    private final Set<Integer> snapshottedPlayers = new HashSet<>();

    /** Called once after the GUI profile has been initialized. Default is off. */
    public static synchronized void configure(File userDir) {
        try {
            TelemetryStorage store = new TelemetryStorage(userDir);
            sessionDirectory = store.enabled() ? store.directory().toFile() : null;
        } catch (RuntimeException e) {
            sessionDirectory = null;
            System.err.println("Arcane Anvil Dev telemetry preference unavailable: " + e);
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
        if (testSession) return testSessionDirectory;
        String override = System.getProperty("forge.telemetry.dir", "").trim();
        return override.isEmpty() ? sessionDirectory : new File(override);
    }

    public synchronized void start(Game game, Player first) {
        try {
            if (game.getMaingame() != null || game.isSimulationCopy()) return;
            if (record == null) {
                File dir = destination();
                if (dir == null) return;
                record = new TelemetryFile(dir.toPath(), UUID.randomUUID().toString(), testSession);
            }
            segment++;
            snapshottedPlayers.clear();
            activeCastAttempts.clear();
            List<Object> players = new ArrayList<>();
            for (Player p : game.getRegisteredPlayers()) {
                Map<String, Object> data = player(p);
                data.put("commanders", cards(p.getCommanders()));
                data.put("deck", p.getRegisteredPlayer().getDeck().getName());
                players.add(data);
            }
            record.add(fields("event", "game_start", "segment", segment,
                    "build", ForkBuildInfo.getDetails(), "build_info", fields(
                            "fork_version", ForkBuildInfo.getForkVersion(),
                            "upstream_version", ForkBuildInfo.getUpstreamVersion(),
                            "git_commit", ForkBuildInfo.getGitCommit(),
                            "build_utc", ForkBuildInfo.getBuildUtc(),
                            "dirty", ForkBuildInfo.getGitCommit().endsWith("-dirty")), "format", game.getRules().hasAppliedVariant(GameType.Commander)
                            ? GameType.Commander.name() : game.getRules().getGameType().name(),
                    "base_game_type", game.getRules().getGameType().name(),
                    "applied_variants", appliedVariants(game),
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
            event.put("destination", zoneName(c.getZone()));
            record.add(event);
        } catch (RuntimeException e) { fail(e); }
    }

    /** Called after the engine increments the active player's actual turn count. */
    public synchronized void turnStarted(Player p) {
        if (record == null) return;
        try { record.add(base("turn_start", p)); }
        catch (RuntimeException e) { fail(e); }
    }

    public synchronized void landPlayed(Player p, String origin, Card after, SpellAbility cause) {
        if (record == null) return;
        try {
            Map<String, Object> event = base("land_played", p);
            event.put("card", card(after));
            event.put("origin", origin);
            event.put("destination", zoneName(after.getZone()));
            event.put("lands_played_this_turn", p.getLandsPlayedThisTurn());
            causeFields(event, cause);
            record.add(event);
        } catch (RuntimeException e) { fail(e); }
    }

    /** An engine-accepted cast/activation, not a card merely moved onto the stack. */
    public synchronized void ability(String type, SpellAbility sa, String status) {
        if (record == null) return;
        try {
            Player p = sa.getActivatingPlayer();
            if (p == null) p = sa.getHostCard().getController();
            Map<String, Object> event = base(type, sa.getHostCard().getGame(), p);
            event.put("card", card(sa.getHostCard()));
            event.put("ability_id", sa.getId());
            event.put("spell", sa.isSpell());
            event.put("copied", sa.isCopied());
            event.put("triggered", sa.isTrigger());
            event.put("mana_ability", sa.isManaAbility());
            event.put("status", status);
            CastAttempt attempt = findCastAttempt(sa.getHostCard());
            if (attempt != null && sa.isSpell()) event.put("cast_attempt_id", attempt.id);
            record.add(event);
        } catch (RuntimeException e) { fail(e); }
    }

    public synchronized void zoneChanged(Card c, Zone from, Zone to, SpellAbility cause) {
        if (record == null) return;
        try {
            if (from == to) return; // reorder within the same zone is not a zone transition
            // Zone owner is not necessarily the player responsible for the effect.
            Player p = to == null ? null : to.getPlayer();
            if (p == null && from != null) p = from.getPlayer();
            if (p == null) p = c.getOwner();
            Map<String, Object> event = base("zone_change", c.getGame(), p);
            event.put("card", card(c));
            event.put("origin", zoneName(from));
            event.put("destination", zoneName(to));
            event.put("origin_player_id", from == null ? null : playerId(from.getPlayer()));
            event.put("destination_player_id", to == null ? null : playerId(to.getPlayer()));
            CastAttempt attempt = findCastAttempt(c);
            if (attempt != null) {
                event.put("cast_attempt_id", attempt.id);
                if (to != null && to.getZoneType() == ZoneType.Stack) attempt.enteredStack = true;
            }
            causeFields(event, cause);
            record.add(event);
        } catch (RuntimeException e) { fail(e); }
    }

    public synchronized void discarded(Player p, Card c, SpellAbility cause, boolean effect) {
        if (record == null) return;
        try {
            Map<String, Object> event = base("card_discarded", p);
            event.put("card", card(c));
            event.put("destination", zoneName(c.getZone()));
            event.put("effect", effect);
            causeFields(event, cause);
            record.add(event);
        } catch (RuntimeException e) { fail(e); }
    }

    /** Before multiplayer removal of a defeated player's cards. */
    public synchronized void playerLost(Player p) {
        if (record == null) return;
        try { finalSnapshots(p, "before_elimination"); }
        catch (RuntimeException e) { fail(e); }
    }

    private void finalSnapshots(Player p, String reason) {
        if (!snapshottedPlayers.add(p.getId())) return;
        Map<String, Object> hand = base("game_end_hand", p);
        hand.put("snapshot_reason", reason);
        hand.put("cards", cards(p.getCardsIn(ZoneType.Hand)));
        record.add(hand);
        Map<String, Object> battlefield = base("game_end_battlefield", p);
        battlefield.put("snapshot_reason", reason);
        battlefield.put("cards", cards(p.getCardsIn(ZoneType.Battlefield, false)));
        record.add(battlefield);
    }

    private static List<String> appliedVariants(Game game) {
        List<String> variants = new ArrayList<>();
        for (GameType type : GameType.values()) {
            if (game.getRules().hasAppliedVariant(type)) variants.add(type.name());
        }
        return variants;
    }

    /** Native newest-first, unfiltered log snapshot. Bound separately from the event journal. */
    private static Map<String, Object> captureStandardLog(Game game) {
        final int limit = 8 * 1024 * 1024;
        try {
            List<?> entries = game.getGameLog().getLogEntries(null);
            StringBuilder text = new StringBuilder();
            int captured = 0;
            for (Object entry : entries) {
                String line = String.valueOf(entry);
                if (line.length() + 1 > limit - text.length()) break;
                text.append(line).append('\n');
                captured++;
            }
            return fields("order", "newest_first", "capture_point", "after_game_outcome_event",
                    "complete", captured == entries.size(), "entry_count", entries.size(),
                    "captured_entries", captured, "text", text.toString());
        } catch (RuntimeException ex) {
            return fields("complete", false, "error", ex.getClass().getSimpleName(), "text", "");
        }
    }

    /** Opaque handle for a human spell casting attempt; not itself a successful spell cast. */
    public static final class CastAttempt {
        private final long id;
        private final Player player;
        private final int cardId;
        private final int abilityId;
        private final Map<String, Object> originalCard;
        private final Zone origin;
        private boolean enteredStack;
        private CastAttempt(long id, Player p, SpellAbility sa) {
            this.id = id;
            player = p;
            Card c = sa.getHostCard();
            cardId = c.getId();
            abilityId = sa.getId();
            originalCard = card(c);
            origin = c.getZone();
        }
    }

    public synchronized CastAttempt beginCastAttempt(Player p, SpellAbility sa) {
        if (record == null || sa == null || !sa.isSpell()) return null;
        try {
            CastAttempt attempt = new CastAttempt(++nextCastAttempt, p, sa);
            Map<String, Object> event = base("spell_cast_attempt", p);
            event.put("cast_attempt_id", attempt.id);
            event.put("ability_id", attempt.abilityId);
            event.put("card", attempt.originalCard);
            event.put("origin", zoneName(attempt.origin));
            record.add(event);
            activeCastAttempts.add(attempt);
            return attempt;
        } catch (RuntimeException ex) { fail(ex); return null; }
    }

    private CastAttempt findCastAttempt(Card c) {
        if (c == null) return null;
        for (int i = activeCastAttempts.size() - 1; i >= 0; i--) {
            CastAttempt attempt = activeCastAttempts.get(i);
            if (attempt.cardId == c.getId()) return attempt;
        }
        return null;
    }

    public synchronized void endCastAttempt(CastAttempt attempt, boolean played) {
        if (attempt == null || !activeCastAttempts.remove(attempt) || record == null) return;
        try {
            Map<String, Object> event = base(played ? "spell_cast_attempt_finished" : "spell_cast_cancelled", attempt.player);
            event.put("cast_attempt_id", attempt.id);
            event.put("ability_id", attempt.abilityId);
            event.put("card", attempt.originalCard);
            event.put("origin", zoneName(attempt.origin));
            event.put("entered_stack", attempt.enteredStack);
            event.put("status", played ? "play_returned_true" : "play_returned_false");
            if (!played) {
                // The engine sometimes restores a zone directly, bypassing normal move hooks.
                // Check actual membership of the original zone, rather than a possibly stale card reference.
                Card restored = null;
                if (attempt.origin != null) {
                    for (Card c : attempt.origin.getCards()) {
                        if (c.getId() == attempt.cardId) { restored = c; break; }
                    }
                }
                event.put("restored_to_origin", restored != null);
                event.put("restored_zone", restored == null ? null : zoneName(attempt.origin));
                event.put("restored_card", restored == null ? null : card(restored));
            }
            record.add(event);
        } catch (RuntimeException ex) { fail(ex); }
    }

    public synchronized void abortCastAttempt(CastAttempt attempt) {
        if (attempt == null || !activeCastAttempts.remove(attempt) || record == null) return;
        try {
            Map<String, Object> event = base("spell_cast_attempt_aborted", attempt.player);
            event.put("cast_attempt_id", attempt.id);
            event.put("card", attempt.originalCard);
            record.add(event);
        } catch (RuntimeException ex) { fail(ex); }
    }

    private static Integer playerId(Player p) { return p == null ? null : p.getId(); }
    private static String zoneName(Zone z) { return z == null ? null : z.getZoneType().name(); }
    private static void causeFields(Map<String, Object> event, SpellAbility cause) {
        event.put("cause_ability_id", cause == null ? null : cause.getId());
        event.put("cause_card_id", cause == null || cause.getHostCard() == null ? null : cause.getHostCard().getId());
        event.put("cause_player_id", cause == null ? null : playerId(cause.getActivatingPlayer()));
    }

    public synchronized void finish(Game game, GameEndReason reason, GameOutcome outcome) {
        if (record == null) return;
        try {
            List<Object> players = new ArrayList<>();
            for (Player p : game.getRegisteredPlayers()) {
                Map<String, Object> data = player(p);
                finalSnapshots(p, "game_end");
                data.put("personal_turn", p.getTurn());
                data.put("won", p.getOutcome() != null && p.getOutcome().hasWon());
                data.put("life", p.getLife());
                data.put("loss_reason", p.getOutcome() == null || p.getOutcome().lossState == null
                        ? null : p.getOutcome().lossState.name());
                players.add(data);
            }
            Map<String, Object> ending = fields("event", "game_end", "segment", segment, "reason", String.valueOf(reason),
                    "draw", outcome.isDraw(), "turn", game.getPhaseHandler().getTurn(),
                    "players", players, "utc", Instant.now().toString());
            record.finish(ending, captureStandardLog(game));
        } catch (IOException | RuntimeException e) { fail(e); }
        finally { record = null; }
    }

    private Map<String, Object> base(String type, Player p) {
        return base(type, p.getGame(), p);
    }
    private Map<String, Object> base(String type, Game game, Player p) {
        Map<String, Object> data = p == null ? fields("player_id", null, "player", null) : player(p);
        data.put("event", type);
        data.put("segment", segment);
        data.put("turn", game.getPhaseHandler().getTurn());
        data.put("phase", game.getPhaseHandler().getPhase() == null ? null : game.getPhaseHandler().getPhase().name());
        data.put("personal_turn", p == null ? null : p.getTurn());
        Player active = game.getPhaseHandler().getPlayerTurn();
        data.put("active_player_id", playerId(active));
        data.put("active_personal_turn", active == null ? null : active.getTurn());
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
        return fields("id", c.getId(), "name", c.getName(), "land", c.isLand(),
                "object_timestamp", c.getGameTimestamp(), "owner_id", playerId(c.getOwner()),
                "controller_id", playerId(c.getController()), "token", c.isToken(),
                "commander", c.isCommander(), "tapped", c.isTapped());
    }

    static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }

    private void fail(Exception e) {
        record = null; // Telemetry failure must not stop the game.
        System.err.println("Arcane Anvil Dev telemetry disabled for this game: " + e);
    }
}
