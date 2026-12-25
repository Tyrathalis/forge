package forge.ai.anvil;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.player.Player;
import forge.game.player.PlayerController;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * Witnesses for the check of Neon's review of the fork's v2 code at 4bc6730898 (the claims nobody else checked).
 * Each test asserts the property the design states; a failure is the claim reproduced. Each also prints what it
 * saw, prefixed "[checkC]".
 */
public class V2ReviewCheckCTest extends V2SeatFixture {

    private static void say(final String s) {
        System.out.println("[checkC] " + s);
    }

    // ------------------------------------------------------------------
    // helpers

    /** The loop tripwire's state of a game, read by reflection: the last key, the streak, the probe flag, the skip. */
    static String loop(final Game g) {
        try {
            final Field f = Census.class.getDeclaredField("loops");
            f.setAccessible(true);
            final Object st = ((Map<?, ?>) f.get(null)).get(g);
            if (st == null) {
                return "none";
            }
            final StringBuilder sb = new StringBuilder();
            for (final String name : new String[] {"lastKey", "n", "allProbe", "skip"}) {
                final Field x = st.getClass().getDeclaredField(name);
                x.setAccessible(true);
                sb.append(name).append('=').append(x.get(st)).append(' ');
            }
            return sb.toString().trim();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static V2Opt.Built option(final Game game, final Player p, final Card host) {
        for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
            if (b.way.base.getHostCard() == host && !b.way.base.isLandAbility()) {
                return b;
            }
        }
        throw new AssertionError("no option of " + host + " passes the engine's play test");
    }

    static V2BoundTest.Asked number(final List<V2BoundTest.Asked> asks, final String q) {
        for (final V2BoundTest.Asked a : asks) {
            if (a.form.equals("number") && q.equals(a.q) && a.cb.startsWith("announceRequirements")) {
                return a;
            }
        }
        return null;
    }

    private Card ready(final String name, final Player p, final boolean dummy) {
        final Card c = addCard(name, p);
        c.setTapped(false);
        c.setSickness(false);
        return c;
    }

    /** Every place a key is written outside a `face` object. */
    private List<String> bare(final String own) {
        final List<String> out = new ArrayList<>();
        final Matcher m0 = Pattern.compile("\"ak\":\"([0-9a-f]{16})\"").matcher("");
        for (final String l : lines) {
            final Matcher m = m0.reset(l);
            while (m.find()) {
                if (!m.group(1).equals(own)) {
                    continue;
                }
                final String before = l.substring(Math.max(0, m.start() - 8), m.start());
                if (!"\"face\":{".equals(before)) {
                    out.add(l.length() > 900 ? l.substring(0, 900) : l);
                }
            }
        }
        return out;
    }

    private String faceKey() {
        for (final String l : lines) {
            final Matcher m = Pattern.compile("\"face\":\\{\"ak\":\"([0-9a-f]{16})\"").matcher(l);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    /** The array that follows `key` in a record, brackets matched (strings skipped). */
    static String array(final String rec, final String key) {
        final int at = rec.indexOf(key);
        if (at < 0) {
            return "";
        }
        int depth = 0;
        boolean str = false;
        for (int i = at + key.length() - 1; i < rec.length(); i++) {
            final char ch = rec.charAt(i);
            if (str) {
                if (ch == '\\') {
                    i++;
                } else if (ch == '"') {
                    str = false;
                }
            } else if (ch == '"') {
                str = true;
            } else if (ch == '[' || ch == '{') {
                depth++;
            } else if ((ch == ']' || ch == '}') && --depth == 0) {
                return rec.substring(at, i + 1);
            }
        }
        return rec.substring(at);
    }

    /** The entity a record's observation writes for card `id`, as written; null where none. */
    static String entity(final String rec, final int id) {
        final int at = rec.indexOf("{\"e\":" + id + ",\"n\":");
        if (at < 0) {
            return null;
        }
        int depth = 0;
        for (int i = at; i < rec.length(); i++) {
            final char ch = rec.charAt(i);
            if (ch == '{') {
                depth++;
            } else if (ch == '}' && --depth == 0) {
                return rec.substring(at, i + 1);
            }
        }
        return rec.substring(at);
    }

    // ------------------------------------------------------------------
    // N1: a face-up copy of a face-down creature that an effect then names

    @Test
    public void n1ANamedCopyOfAFaceDownCreatureIsNotNamedByTheHiddenCard() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player o = oppOf(game);
        // the seat's own face-down Abzan Guide, which the opponent may not see (Quasiduplicate copies only the
        // caster's creatures); the token copy is face up and nameless, and is public
        final Card guide = addCard("Abzan Guide", p);
        guide.turnFaceDown(true);
        guide.setSickness(false);
        addCards("Island", 3, p);
        final Card quasi = addCardToZone("Quasiduplicate", p, ZoneType.Hand);
        final Script script = new Script().play(quasi);
        script.on("chooseTargetsFor", null, a -> picks(a, "\"e\":" + guide.getId()));
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        Card token = null;
        for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
            if (c.isToken()) {
                token = c;
            }
        }
        AssertJUnit.assertNotNull(state(game), token);
        final String before = V2Know.nameOf(token);
        final Card wp = addCard("Witness Protection", p);
        wp.attachToEntity(token, null);
        game.getAction().checkStaticAbilities();
        round(game);
        final String after = V2Know.nameOf(token);
        String ent = null;
        for (final String l : records("dec")) {
            final String e = entity(l, token.getId());
            if (e != null) {
                ent = e;
            }
        }
        say("N1 token getName before=\"" + before + "\" after aura getName=\"" + token.getName() + "\" paper="
                + (token.getPaperCard() == null ? null : token.getPaperCard().getName()) + " faceDown="
                + token.isFaceDown() + " nameOf=\"" + after + "\"; last entity " + ent);
        AssertJUnit.assertFalse("the face-up token copy of the seat's face-down card is written under the hidden "
                + "card's name, to every seat: " + ent, "Abzan Guide".equals(after));
    }

    // ------------------------------------------------------------------
    // N2: a copy of a face-down spell on the stack (Lithoform Engine)

    private List<String> copyFaceDownSpell(final String name, final StringBuilder sb) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Plains", 7, p);
        final Card engine = addCard("Lithoform Engine", p);
        engine.setTapped(false);
        final Card c = addCardToZone(name, p, ZoneType.Hand);
        final Script script = new Script().play(c, "face down").play(engine, "permanent spell");
        sit(game, p, script);
        frame(game);
        round(game);            // cast face down
        round(game);            // copy it
        resolve(game);
        round(game);
        V2Frame.flush();
        final String own = faceKey();
        final List<String> bare = own == null ? List.of() : bare(own);
        int copies = 0;
        for (final Card t : p.getCardsIn(ZoneType.Battlefield)) {
            if (t.isToken()) {
                copies++;
                sb.append(name).append(": copy token ").append(t.getId()).append(" faceDown=").append(t.isFaceDown())
                        .append(" nameOf=\"").append(V2Know.nameOf(t)).append("\" name=\"").append(t.getName())
                        .append("\"\n");
            }
        }
        sb.append(name).append(": copies on the battlefield ").append(copies).append(", own key ").append(own)
                .append(", written bare ").append(bare.size()).append(" times\n");
        for (final String b : bare) {
            sb.append("   bare: ").append(b, 0, Math.min(400, b.length())).append('\n');
        }
        // what the other seat is given: the events and the stack, faces and names and labels taken out
        final List<String> pub = new ArrayList<>();
        for (final String l : lines) {
            if (l.startsWith("{\"k\":\"ev\"") || l.startsWith("{\"k\":\"dec\"") && l.contains("\"stack\":[")) {
                String s = l;
                if (s.startsWith("{\"k\":\"dec\"")) {
                    s = array(s, "\"stack\":[");
                }
                pub.add(s.replaceAll(",\"face\":\\{\"ak\":\"[0-9a-f]+\",\"see\":\\[[0-9,]*\\]\\}", "")
                        .replaceAll("\"n\":\"[^\"]*\",?", "").replaceAll("\"lbl\":\"(?:[^\"\\\\]|\\\\.)*\",?", "")
                        .replaceAll("\"(message|stackDescription)\":\"(?:[^\"\\\\]|\\\\.)*\"", ""));
            }
        }
        sb.append(name).append(": counters ").append(counters(game)).append('\n');
        return pub;
    }

    @Test
    public void n2ACopyOfAFaceDownSpellKeepsTheFaceHidden() {
        final StringBuilder sb = new StringBuilder();
        final List<String> a = copyFaceDownSpell("Abzan Guide", sb);
        final String own = faceKey();
        final List<String> bare = own == null ? List.of() : bare(own);
        closeFrame();
        final List<String> b = copyFaceDownSpell("Ainok Tracker", sb);
        say("N2\n" + sb);
        int diff = -1;
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            if (!a.get(i).equals(b.get(i))) {
                diff = i;
                break;
            }
        }
        if (diff >= 0) {
            say("N2 first public difference:\n  guide:   " + a.get(diff) + "\n  tracker: " + b.get(diff));
        }
        AssertJUnit.assertTrue("the face-down spell's own key is written outside face:\n" + sb, bare.isEmpty());
        AssertJUnit.assertEquals("what the other seat is given differs between the two faces (first at " + diff + ")",
                a.size(), b.size());
        AssertJUnit.assertEquals("what the other seat is given differs between the two faces", -1, diff);
    }

    // ------------------------------------------------------------------
    // N3: Clone that copies a face-down creature

    @Test
    public void n3ACloneOfAFaceDownCreatureIsNameless() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player o = oppOf(game);
        final Card guide = addCard("Abzan Guide", o);
        guide.turnFaceDown(true);
        addCards("Island", 4, p);
        final Card clone = addCardToZone("Clone", p, ZoneType.Hand);
        final Script script = new Script().play(clone);
        script.on("confirm", null, a -> a.form.equals("yes_no") ? List.of(1) : null);
        script.on("chooseSingleEntityForEffect", null, a -> has(a.opts, e(guide)) ? picks(a, e(guide)) : null);
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
        final Card now = game.getCardState(clone);
        String ent = null;
        for (final String l : records("dec")) {
            final String e = entity(l, now.getId());
            if (e != null) {
                ent = e;
            }
        }
        say("N3 clone zone=" + zone(game, clone) + " getName=\"" + now.getName() + "\" copiedPermanent="
                + now.getCopiedPermanent() + " cloned=" + now.isCloned() + " nameOf=\"" + V2Know.nameOf(now)
                + "\" pt=" + now.getNetPower() + "/" + now.getNetToughness() + " entity " + ent + "\n asks "
                + script.dump());
        AssertJUnit.assertEquals("a Clone that copied a face-down creature is nameless (rule 708.2/707.2)", "",
                V2Know.nameOf(now));
    }

    // ------------------------------------------------------------------
    // N5: a play effect outside the sub-ability chain (Abstract Performance's UnchosenPile)

    private List<String> abstractPerformance(final String hidden, final StringBuilder sb) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player o = oppOf(game);
        final int seat = game.getRegisteredPlayers().indexOf(p);
        o.dangerouslySetController(new PlayerControllerAi(game, o, o.getLobbyPlayer()) {
            @Override
            public boolean chooseCardsPile(final SpellAbility sa, final CardCollectionView pile1,
                    final CardCollectionView pile2, final String faceUp) {
                return false;       // the face-up pile goes to the graveyard; the face-down pile is played from
            }
        });
        addCards("Island", 6, p);
        for (int i = 0; i < 7; i++) {
            addCardToZone("Island", p, ZoneType.Library);
        }
        final Card h = createCard(hidden, p);
        h.setGameTimestamp(game.getNextTimestamp());
        p.getZone(ZoneType.Library).add(h, 0);
        final Card ap = addCardToZone("Abstract Performance", p, ZoneType.Hand);
        final Script script = new Script().play(ap);
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
        final Map<String, Integer> n = counters(game);
        sb.append(hidden).append(": now in ").append(zone(game, h)).append("; asks ").append(script.dump())
                .append("\n fd_play_window=").append(n.get("fd_play_window")).append('\n');
        final List<String> out = new ArrayList<>();
        for (final String l : records("dec")) {
            final String e = entity(l, h.getId());
            if (e != null) {
                sb.append("  ").append(new Dec(l).name()).append(": ").append(e).append('\n');
                if (e.contains("\"z\":\"exile\"")) {
                    out.add(e.replaceAll("\"n\":\"[^\"]*\",?", ""));
                }
            }
        }
        sb.append("  seat=").append(seat).append('\n');
        return out;
    }

    @Test
    public void n5APlayEffectInAnUnchosenPileDisclosesNothing() {
        final StringBuilder sb = new StringBuilder();
        final List<String> a = abstractPerformance("Grizzly Bears", sb);
        say("N5\n" + sb);
        for (final String e : a) {
            AssertJUnit.assertTrue("a face-down exiled card is written face up, known to every seat, while the play "
                    + "effect decides: " + e + "\n" + sb, e.contains("\"fd\":1"));
        }
    }

    // ------------------------------------------------------------------
    // N8: Stonecoil Serpent at X=50 under Contamination with three different lands

    /** A payment no order of sources could make is the X's failure: X=50 is excluded at the next ask, and the
     *  option is not closed on tapping orders. The script answers 50 while it is open, then 1. */
    @Test
    public void n8AnUnpayableXIsExcludedBeforeTheOptionClosesWhole() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Contamination", p);
        addCard("Mountain", p);
        addCard("Forest", p);
        addCard("Plains", p);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        final Script script = new Script().play(coil).play(coil).play(coil).play(coil).play(coil);
        script.on("announceRequirements", null,
                a -> a.lo <= 50 && a.hi >= 50 && !a.out.contains(List.of(50)) ? List.of(50) : List.of(1));
        script.on("", null, a -> a.firstOpen());
        sit(game, p, script);
        frame(game);
        for (int i = 0; i < 6 && zone(game, coil) == ZoneType.Hand; i++) {
            round(game);
        }
        final Map<String, Integer> n = counters(game);
        say("N8 coil in " + zone(game, coil) + "; counters " + n + "\n asks " + script.dump());
        AssertJUnit.assertEquals("the short payment is the X's: " + n, 1, count(n, "pay_short"));
        AssertJUnit.assertEquals("X=50 is excluded, and nothing closes whole: " + n, 0, count(n, "closed_whole"));
        AssertJUnit.assertEquals("the Serpent is cast at X=1" + script.dump(), ZoneType.Stack, zone(game, coil));
    }

    /** N8's board with a filter land among the sources, where what they made depended on the ability picked: the
     *  failure is not called short, and it stays the last pick's. */
    @Test
    public void n8AFilterLandLeavesTheFailureToTheLastPick() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Contamination", p);
        addCard("Mountain", p);
        addCard("Forest", p);
        addCard("Graven Cairns", p);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        final Script script = new Script().play(coil).play(coil).play(coil);
        script.on("announceRequirements", null,
                a -> a.lo <= 50 && a.hi >= 50 && !a.out.contains(List.of(50)) ? List.of(50) : List.of(1));
        script.on("", null, a -> a.firstOpen());
        sit(game, p, script);
        frame(game);
        for (int i = 0; i < 3 && zone(game, coil) == ZoneType.Hand; i++) {
            round(game);
        }
        final Map<String, Integer> n = counters(game);
        say("N8 filter: coil in " + zone(game, coil) + "; counters " + n);
        AssertJUnit.assertTrue("the payment reached a dead end: " + n, count(n, "pay_dead_end") > 0);
        AssertJUnit.assertEquals("no payment is called short: " + n, 0, count(n, "pay_short"));
    }

    // ------------------------------------------------------------------
    // N11: the stock answer of a faulted priority ask draws from the game's random stream before the mark

    private static final class FaultOnce implements V2Answerer {
        final boolean fault;
        final Card play;
        int priority;
        String why;

        FaultOnce(final boolean fault, final Card play) {
            this.fault = fault;
            this.play = play;
        }

        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            why = null;
            if (a.priority) {
                if (priority++ == 0) {
                    if (fault) {
                        why = "model_error";
                        return null;
                    }
                    final int at = find(a.opts, e(play));
                    return List.of(at < 0 ? 0 : at);
                }
                return List.of(0);
            }
            final List<Integer> f = a.firstOpen();
            return f == null ? Script.least(a) : f;
        }

        @Override
        public String fault() {
            return why;
        }

        @Override
        public double[] logp() {
            return new double[] {0.0};
        }

        @Override
        public String by() {
            return "model";
        }

        @Override
        public String name() {
            return "fault-once";
        }

        @Override
        public Object save() {
            return null;
        }

        @Override
        public void restore(final Object saved) {
        }
    }

    private Map<String, Integer> refusedOnce(final boolean fault, final int life, final StringBuilder sb) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        // Blaze, lethal at the opponent's 2 life: the heuristic's X-damage logic draws percentTrue(hold chance)
        // from the game's stream every time it deliberates, and then casts it as lethal
        oppOf(game).setLife(2, null);
        addCards("Mountain", 3, p);
        final Card hr = addCardToZone("Blaze", p, ZoneType.Hand);
        final FaultOnce ans = new FaultOnce(fault, hr);
        sit(game, p, ans);
        frame(game);
        V2Controller.proof = new V2Controller.Proof() {
            boolean done;

            @Override
            public void asked(final Game g, final Player pl, final boolean again) {
                sb.append(" asked(again=").append(again).append(", rng=").append(forge.util.MyRandom.callCount())
                        .append(")");
            }

            @Override
            public int marking(final Game g, final Player pl, final SpellAbility sa, final String option) {
                sb.append(" mark(rng=").append(forge.util.MyRandom.callCount()).append(")");
                return MARK;
            }

            @Override
            public void marked(final Game g) {
            }

            @Override
            public int inject(final Game g, final int ordinal, final String callback, final boolean cancellable) {
                return NONE;
            }

            @Override
            public boolean stood(final Game g, final Player pl) {
                if (!done) {
                    done = true;
                    return true;        // refused once it stood: the undo point's injection at the end
                }
                return false;
            }

            @Override
            public void undone(final Game g, final Player pl, final String option, final String why,
                    final boolean injected, final boolean clean) {
                sb.append(" undone(").append(why).append(", rng=").append(forge.util.MyRandom.callCount()).append(")");
            }

            @Override
            public void committed(final Game g, final Player pl) {
            }
        };
        round(game);
        round(game);
        final Map<String, Integer> n = counters(game);
        sb.append("\n  fault=").append(fault).append(" life=").append(life).append(" hr in ").append(zone(game, hr))
                .append(" counters ").append(n);
        return n;
    }

    @Test
    public void n11AFaultedPriorityAnswerKeepsTheWindowsExclusions() {
        final StringBuilder sb = new StringBuilder();
        Map<String, Integer> faulted = null;
        int life = 0;
        for (final int l : new int[] {20}) {
            faulted = refusedOnce(true, l, sb);
            life = l;
            closeFrame();
            if (count(faulted, "undo") > 0) {
                break;
            }
        }
        final Map<String, Integer> control = refusedOnce(false, life, sb);
        say("N11" + sb);
        AssertJUnit.assertTrue("the faulted run reached a refusal: " + sb, count(faulted, "undo") > 0);
        AssertJUnit.assertEquals("the control (no fault) does not relist: " + sb, 0,
                count(control, "relisted_after_undo"));
        AssertJUnit.assertEquals("a faulted priority answer relists after the undo and wipes the window: " + sb, 0,
                count(faulted, "relisted_after_undo"));
    }

    // ------------------------------------------------------------------
    // N12: the recorded heuristic seat with the writer on caps as it does with the writer off

    private int capAt(final boolean writer, final Consumer<Player> board, final StringBuilder sb, final String label) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        board.accept(p);
        final PlayerController c = writer ? new V2Recorder(game, p, p.getLobbyPlayer())
                : new CensusPlayerController(game, p, p.getLobbyPlayer());
        p.dangerouslySetController(c);
        if (writer) {
            frame(game);
        }
        int at = 0;
        for (int i = 1; i <= 600; i++) {
            c.chooseSpellAbilityToPlay();
            if (i <= 2) {
                sb.append("  ").append(label).append(writer ? " writer on " : " writer off").append(" after call ")
                        .append(i).append(": ").append(loop(game)).append('\n');
            }
            if (game.isGameOver()) {
                at = i;
                break;
            }
        }
        sb.append("  ").append(label).append(writer ? " writer on " : " writer off").append(" capped at call ")
                .append(at).append(" (").append(game.getAnvilCapReason()).append(")\n");
        if (writer) {
            sb.append("  ").append(label).append(" probe counters ");
            for (final Map.Entry<String, Integer> e : counters(game).entrySet()) {
                if (e.getKey().startsWith("probe:")) {
                    sb.append(e.getKey()).append('=').append(e.getValue()).append(' ');
                }
            }
            sb.append('\n');
            closeFrame();
        }
        return at;
    }

    private void sameCap(final String label, final Consumer<Player> board) {
        final StringBuilder sb = new StringBuilder();
        final int off = capAt(false, board, sb, label);
        final int on = capAt(true, board, sb, label);
        say("N12 " + label + "\n" + sb);
        AssertJUnit.assertEquals("the recorded seat caps at another call with the writer on:\n" + sb, off, on);
    }

    @Test
    public void n12aARepeatedPriorityCapsAlikeWithLandsAndACreature() {
        sameCap("lands+bears", p -> {
            addCards("Forest", 2, p);
            addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        });
    }

    @Test
    public void n12bARepeatedPriorityCapsAlikeWithACostReducer() {
        sameCap("electromancer+bolt", p -> {
            addCards("Mountain", 1, p);
            addCard("Goblin Electromancer", p);
            addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        });
    }

    @Test
    public void n12cARepeatedPriorityCapsAlikeWithADelveSpell() {
        sameCap("delve", p -> {
            addCards("Island", 1, p);
            for (int i = 0; i < 6; i++) {
                addCardToZone("Island", p, ZoneType.Graveyard);
            }
            addCardToZone("Treasure Cruise", p, ZoneType.Hand);
        });
    }

    // ------------------------------------------------------------------
    // N15 and N14: a judged play counts on the real game's loop state

    @Test
    public void n15AJudgedPlayDoesNotAdvanceTheGamesLoopCount() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Forest", 2, p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final V2Controller seat = sit(game, p, new Script());
        frame(game);
        final V2Opt.Built opt = option(game, p, bears);
        final String before = loop(game);
        final String r1 = seat.audit.judge(opt, V2Judge.seeded(1));
        final String after1 = loop(game);
        int at = 0;
        for (int k = 2; k <= 600 && !game.isGameOver(); k++) {
            seat.audit.judge(opt, V2Judge.seeded(k));
            if (game.isGameOver()) {
                at = k;
            }
        }
        say("N15 before: " + before + "\n  after one judged play (" + r1 + "): " + after1 + "\n  capped by judging at "
                + "play " + at + " (" + game.getAnvilCapReason() + ") over=" + game.isGameOver());
        AssertJUnit.assertEquals("a judged play changed the real game's loop state", before, after1);
        AssertJUnit.assertFalse("judging alone capped the game: " + game.getAnvilCapReason(), game.isGameOver());
    }

    // ------------------------------------------------------------------
    // N16 to N20: the bounds

    private V2Controller seat(final Game game) {
        final V2Controller c = sit(game, seatOf(game), new Script());
        frame(game);
        return c;
    }

    @Test
    public void n16aKatarasWaterbendIsOpenWithThreeCreatures() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card katara = ready("Katara, Water Tribe's Hope", p, true);
        for (int i = 0; i < 3; i++) {
            ready("Grizzly Bears", p, true);
        }
        final V2Controller seat = seat(game);
        final V2Opt.Built b = option(game, p, katara);
        final boolean pays = V2BoundTest.pays(seat, b, Map.of("X", 1));
        final List<V2BoundTest.Asked> asked = V2BoundTest.asked(seat, b, new HashMap<>(), null);
        say("N16a Katara listed shut=" + b.shut + "; judge pays X=1: " + pays + "; asks with bounds on " + asked);
        AssertJUnit.assertTrue("the judge pays Katara's waterbend at X=1 with three creatures", pays);
        AssertJUnit.assertNull("the listing closes an option the judge pays: " + b.shut, b.shut);
    }

    @Test
    public void n16bCrashingWavesXReachesTheCreatures() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 2, p);
        for (int i = 0; i < 3; i++) {
            ready("Grizzly Bears", p, true);
        }
        addCard("Grizzly Bears", oppOf(game));
        final Card wave = addCardToZone("Crashing Wave", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built b = option(game, p, wave);
        final List<V2BoundTest.Asked> asked = V2BoundTest.asked(seat, b, new HashMap<>(), null);
        final V2BoundTest.Asked x = number(asked, "X");
        final boolean pays2 = V2BoundTest.pays(seat, b, Map.of("X", 2));
        say("N16b Crashing Wave listed shut=" + b.shut + "; X ask " + x + "; judge pays X=2: " + pays2 + "; asks "
                + asked);
        // the claim was not reproduced: Crashing Wave's X is paid as a part of its mana, with no announcement on
        // this build; what holds is that the listing is open where the judge pays
        AssertJUnit.assertTrue("the judge pays Crashing Wave at X=2", pays2);
        AssertJUnit.assertNull("the listing closes an option the judge pays: " + b.shut, b.shut);
        AssertJUnit.assertTrue("X is not capped below what three creatures waterbend: " + x,
                x == null || x.hi >= 2 || x.trunc != null);
    }

    @Test
    public void n17AnAltarSacrificedThreeTimesPaysTheQuarry() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Ashnod's Altar", p);
        for (int i = 0; i < 3; i++) {
            ready("Grizzly Bears", p, true);
        }
        ready("Crystal Quarry", p, true);
        addCard("Grizzly Bears", oppOf(game));
        final Card stp = addCardToZone("Swords to Plowshares", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built b = option(game, p, stp);
        final boolean pays = V2BoundTest.pays(seat, b, new HashMap<>());
        say("N17 Swords listed shut=" + b.shut + " pay=" + (b.pay == null ? null : b.pay.shut) + "; judge pays: "
                + pays);
        AssertJUnit.assertTrue("the judge pays Swords with the Altar three times and the Quarry", pays);
        AssertJUnit.assertNull("the listing closes an option the judge pays: " + b.shut, b.shut);
    }

    @Test
    public void n18AGlitteringFrostForestPaysTwoSnow() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card spirit = ready("Ascendant Spirit", p, true);
        final Card forest = ready("Forest", p, true);
        addCard("Glittering Frost", p).attachToEntity(forest, null);
        game.getAction().checkStaticAbilities();
        // a card put on the battlefield by a test is not yet seen by the trigger handler: without this the Aura's
        // mana never comes, which first read as the engine refusing {S}{S} (O-197, 12-21)
        game.getTriggerHandler().resetActiveTriggers();
        final V2Controller seat = seat(game);
        V2Opt.Built b = null;
        for (final V2Opt.Built x : V2Opt.listingAll(game, p)) {
            if (x.way.base.getHostCard() == spirit
                    && "{S}{S}".equals(String.valueOf(x.way.base.getPayCosts().getTotalMana()))) {
                b = x;
            }
        }
        AssertJUnit.assertNotNull("no {S}{S} option of the Spirit passes the play test; forest snow="
                + forest.isSnow(), b);
        final boolean pays = V2BoundTest.pays(seat, b, new HashMap<>());
        b.way.base.setActivatingPlayer(p);
        final boolean stock = forge.ai.ComputerUtilMana.canPayManaCost(b.way.base, p, 0, false);
        say("N18 forest snow=" + forest.isSnow() + " frost snow=" + forest.getAttachedCards().iterator().next().isSnow()
                + "; {S}{S} listed shut=" + b.shut + "; judge pays: " + pays + "; the heuristic's payability test: "
                + stock);
        // the trigger's mana is made by the Aura, which is snow, so the Forest's one tap pays {S}{S}: the judge pays
        // it, and the listing must leave it open (O-197, 12-21)
        AssertJUnit.assertTrue("the judge pays {S}{S} with the Forest and its Aura's mana", pays);
        AssertJUnit.assertNull("the listing closes an option the judge pays: " + b.shut, b.shut);
    }

    @Test
    public void n19AReflectingPoolPickedFirstPaysTheGeneric() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card pool = ready("Reflecting Pool", p, true);
        ready("Llanowar Elves", p, true);
        ready("Mountain", p, true);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final Script script = new Script().play(bears);
        final boolean[] first = {true};
        script.on("payManaCost", "source", a -> {
            if (first[0] && has(a.opts, e(pool))) {
                first[0] = false;
                return picks(a, e(pool));
            }
            return null;
        });
        sit(game, p, script);
        frame(game);
        round(game);
        final Map<String, Integer> n = counters(game);
        say("N19 bears in " + zone(game, bears) + "; pay_reflect_none=" + n.get("pay_reflect_none") + "; marks "
                + records("mark") + "\n asks " + script.dump());
        AssertJUnit.assertNull("the Pool, picked first, is refused though its red pays the {1}: " + n,
                n.get("pay_reflect_none"));
    }

    @Test
    public void n20AProphericPrismImprovisesWhirOfInvention() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Prophetic Prism", p, true);
        addCards("Island", 3, p);
        for (int i = 0; i < 4; i++) {
            addCardToZone("Sol Ring", p, ZoneType.Library);
        }
        final Card whir = addCardToZone("Whir of Invention", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built b = option(game, p, whir);
        final List<V2BoundTest.Asked> asked = V2BoundTest.asked(seat, b, new HashMap<>(), null);
        final V2BoundTest.Asked x = number(asked, "X");
        final boolean pays1 = V2BoundTest.pays(seat, b, Map.of("X", 1));
        say("N20 Whir listed shut=" + b.shut + "; X ask " + x + "; judge pays X=1: " + pays1);
        AssertJUnit.assertTrue("the judge pays Whir at X=1 by improvising the Prism", pays1);
        AssertJUnit.assertNotNull(x);
        AssertJUnit.assertTrue("Whir's X is capped below 1: " + x, x.hi >= 1 || x.trunc != null);
    }
}
