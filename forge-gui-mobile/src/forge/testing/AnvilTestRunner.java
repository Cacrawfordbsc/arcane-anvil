package forge.testing;

import com.google.common.eventbus.Subscribe;
import forge.Forge;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameState;
import forge.game.GameType;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.event.GameEventSpellResolved;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.telemetry.ForkTelemetry;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.HostedMatch;
import forge.gui.GuiBase;
import forge.gui.control.PlaybackSpeed;
import forge.player.GamePlayerUtil;
import forge.util.ForkBuildInfo;
import forge.util.MyRandom;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

/** Scripted spectator benchmark. No human input, no persistent preference changes. */
public final class AnvilTestRunner {
    private record Request(String id, int tokens, String variant, boolean telemetry,
                           boolean lowMemory, long seed, File output) { }
    private static final AtomicReference<Request> pending = new AtomicReference<>();
    private AnvilTestRunner() { }

    public static void enqueue(String id, int tokens, String variant, boolean telemetry,
                               boolean lowMemory, long seed, File output) {
        if (tokens < 40 || tokens > 500 || variant == null ||
                !List.of("plain", "warden", "cleric").contains(variant)) {
            throw new IllegalArgumentException("tokens must be 40..500; variant plain, warden, or cleric");
        }
        if (!pending.compareAndSet(null, new Request(id, tokens, variant, telemetry, lowMemory, seed, output))) {
            throw new IllegalStateException("benchmark already queued");
        }
    }
    public static boolean hasPending() { return pending.get() != null; }
    public static boolean lowMemoryOverride(boolean saved) {
        Request r = pending.get();
        return r == null ? saved : r.lowMemory();
    }
    public static void startPending() {
        Request r = pending.getAndSet(null);
        if (r == null || !GuiBase.isAndroid()) return;
        try {
            new Run(r).start();
        } catch (RuntimeException | Error e) {
            emit(r, "error", "\"stage\":\"launch\",\"message\":" + quote(e.toString()));
            e.printStackTrace();
        }
    }

    private static long usedBytes() {
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }
    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
    }
    private static void emit(Request r, String stage, String fields) {
        String line = "{\"stage\":" + quote(stage) + ",\"heap_used_bytes\":" + usedBytes()
                + ",\"heap_max_bytes\":" + Runtime.getRuntime().maxMemory()
                + ",\"monotonic_ms\":" + (System.nanoTime() / 1_000_000L)
                + (fields.isEmpty() ? "" : "," + fields) + "}";
        System.out.println("ANVIL_TEST " + r.id() + " " + line);
        try (FileOutputStream out = new FileOutputStream(new File(r.output(), "events.jsonl"), true)) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            System.err.println("ANVIL_TEST " + r.id() + " write_error " + e);
        }
    }

    private static final class Run {
        private final Request r;
        private Game game;
        private int wardenResolved, clericResolved, herdResolved;
        private long started;
        private final boolean warden, cleric;

        Run(Request r) {
            this.r = r;
            warden = !r.variant().equals("plain");
            cleric = r.variant().equals("cleric");
        }

        void start() {
            started = System.nanoTime();
            ForkTelemetry.configureTestSession(r.telemetry() ? new File(r.output(), "telemetry") : null);
            emit(r, "ready", "\"output\":" + quote(r.output().getAbsolutePath())
                    + ",\"build\":" + quote(ForkBuildInfo.getDetails())
                    + ",\"tokens\":" + r.tokens() + ",\"variant\":" + quote(r.variant())
                    + ",\"telemetry\":" + r.telemetry() + ",\"low_memory\":" + Forge.isForkLowMemoryMode()
                    + ",\"seed\":" + r.seed() + ",\"mode\":\"rendered_ai_puzzle_stack\"");
            final HostedMatch match = GuiBase.getInterface().hostMatch();
            match.setInitialSpectatorSpeed(PlaybackSpeed.FAST);
            match.setStartGameHook(() -> {
                game = match.getGame();
                try {
                    // Set on the game thread: MyRandom has thread-local seed handling.
                    MyRandom.setRandom(new Random(r.seed()));
                    game.subscribeToEvents(this);
                    emit(r, "before_setup", "");
                    GameState state = new GameState();
                    String lands = String.join(";", Collections.nCopies(10, "Plains"));
                    String library = String.join(";", Collections.nCopies(30, "Plains"));
                    List<String> lines = new ArrayList<>(List.of("turn=1", "activeplayer=p0", "activephase=MAIN1",
                            "p0life=" + r.tokens(), "p1life=40", "p0library=" + library, "p1library=" + library,
                            "p0hand=Storm Herd|Id:1", "p0putonstack=1", "p1battlefield="));
                    lines.add("p0battlefield=" + lands + (warden ? ";Soul Warden" : "")
                            + (cleric ? ";Cleric Class|ClassLevel:2" : ""));
                    state.parse(lines);
                    state.applyToGame(game);
                    if (game.getStack().isEmpty()) throw new IllegalStateException("Storm Herd was not loaded onto the stack");
                    emit(r, "scenario_loaded", "");
                } catch (RuntimeException | Error e) {
                    emit(r, "error", "\"stage_detail\":\"scenario_setup\",\"message\":" + quote(e.toString()));
                    throw e;
                }
            });
            match.setEndGameHook(this::finish);
            GameRules rules = new GameRules(GameType.Puzzle);
            rules.setGamesPerMatch(1);
            match.startMatch(rules, null, List.of(player("Benchmark"), player("Opponent")), (RegisteredPlayer) null, null);
        }

        private RegisteredPlayer player(String name) {
            Deck deck = new Deck("Anvil benchmark " + name);
            deck.getMain().add("Plains", 30);
            RegisteredPlayer player = new RegisteredPlayer(deck)
                    .setPlayer(GamePlayerUtil.createAiPlayer(name, 0, "Default"));
            player.setStartingHand(0);
            player.setStartingLife(40);
            return player;
        }

        @Subscribe
        public void resolved(GameEventSpellResolved event) {
            if (event.hasFizzled() || event.spell().getHostCard() == null) return;
            String name = event.spell().getHostCard().getName();
            switch (name) {
                case "Storm Herd":
                    herdResolved++;
                    emit(r, "herd_resolved", "\"resolved\":" + herdResolved);
                    break;
                case "Soul Warden": wardenResolved++; break;
                case "Cleric Class": clericResolved++; break;
                default: return;
            }
            int n = wardenResolved + clericResolved;
            if (n > 0 && n % 10 == 0) {
                emit(r, "trigger_progress", "\"warden_resolved\":" + wardenResolved
                        + ",\"cleric_resolved\":" + clericResolved);
            }
        }

        private void finish() {
            try {
                Player p = game.getRegisteredPlayers().get(0);
                int tokens = 0, counters = 0;
                for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                    if (c.isToken() && c.getName().equals("Pegasus Token")) tokens++;
                    counters += c.getCounters(CounterEnumType.P1P1);
                }
                int expectedLife = r.tokens() * (cleric ? 3 : warden ? 2 : 1);
                boolean winner = game.getOutcome() != null && game.getOutcome().isWinner(p.getRegisteredPlayer());
                boolean passed = herdResolved == 1 && tokens == r.tokens() && p.getLife() == expectedLife
                        && wardenResolved == (warden ? r.tokens() : 0)
                        && clericResolved == (cleric ? r.tokens() : 0)
                        && counters == (cleric ? r.tokens() : 0) && winner;
                emit(r, "result", "\"pass\":" + passed + ",\"winner\":" + winner
                        + ",\"tokens\":" + tokens + ",\"expected_tokens\":" + r.tokens()
                        + ",\"life\":" + p.getLife() + ",\"expected_life\":" + expectedLife
                        + ",\"counters\":" + counters + ",\"warden_resolved\":" + wardenResolved
                        + ",\"cleric_resolved\":" + clericResolved + ",\"herd_resolved\":" + herdResolved
                        + ",\"turn\":" + game.getPhaseHandler().getTurn()
                        + ",\"duration_ms\":" + ((System.nanoTime() - started) / 1_000_000L));
            } catch (RuntimeException | Error e) {
                emit(r, "error", "\"stage_detail\":\"finish\",\"message\":" + quote(e.toString()));
                throw e;
            } finally {
                game = null;
            }
        }
    }
}
