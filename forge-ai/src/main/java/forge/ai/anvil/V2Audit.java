package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.player.PlaySpellAbility;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The audit of the option listing's two tests and of the bounds inside an action, for one seat of the model's (Anvil
 * docs/design/v2-contracts.md, 2.4.4 and 2.4.6; O-072), and the payment judge's plays it reads them by. It is off
 * unless -Danvil.v2.check.audit is set. It plays options beside the game ({@link V2Controller#aside}) and leaves the
 * game as it found it.
 */
final class V2Audit {
    private final V2Controller seat;

    V2Audit(V2Controller seat) {
        this.seat = seat;
    }

    private void count(String key) {
        V2Frame.count(seat.getGame(), key);
    }

    /** At every nth priority ask of the seat, each option the engine's play test passes is tried (0: never). */
    static final int AUDIT = Integer.getInteger("anvil.v2.check.audit", 0);
    /** The most options tried at one ask. */
    private static final int AUDIT_MAX = Integer.getInteger("anvil.v2.check.audit.max", 32);
    private static int unsoundPrinted;
    /** How many open options the heuristic could not pay for are printed, for reading why. */
    private static final int AUDIT_PRINT = Integer.getInteger("anvil.v2.check.audit.print", 0);
    private static int openPrinted;
    int priorityAsks;

    /**
     * Tries every option of a listing, those its tests closed among them, and counts each verdict against what
     * came of the option. A trial is the contracts' cross-check: the game is marked, the option is played through
     * the engine's own procedure with the heuristic answering every callback and paying, what came of it is read,
     * and the game is put back to the mark. It runs as a probe, so nothing of it is written and no ask is put.
     * `audit:<verdict>><outcome>` crosses the two; a closed option that stood is a fault of the test that closed
     * it, and is printed. The ask is counted by whether any option stood and whether any was open.
     */
    void audit(Game g, Player p, List<V2Opt.Built> all) {
        if (V2Judge.PLANT != null) {
            count("planted:" + V2Judge.PLANT);      // a show of the audit's power, and no read of the bounds
        }
        int stood = 0;
        int open = 0;
        int unsound = 0;
        int tried = 0;
        for (V2Opt.Built o : all) {
            if (o.way.base.isLandAbility()) {
                stood++;
                open++;
                continue;
            }
            if (tried++ >= AUDIT_MAX) {
                count("audit_capped");
                return;         // an ask not tried whole is not counted as an ask
            }
            String outcome = trial(g, p, o);
            if (g.isGameOver()) {
                return;
            }
            count("audit:" + (o.shut == null ? "open" : o.shut) + ">" + outcome);
            // the payment judge (V2Judge): a closed option paid by the seat's own payment, and an
            // open one with an X answered one past the bound's top, or played with the cuts inside the action read
            // and not applied (the audit of the cuts, O-197). A closed option that stands, an X above the top that
            // stands and a cut answer that stands are each unsound; an open option that stands is not.
            final Cost oc = o.way.base.getPayCosts();
            final boolean hasX = oc != null && oc.getCostMana() != null && oc.getCostMana().getAmountOfX() > 0;
            if (o.shut != null || hasX || CUTS) {
                final String judged = judgeAll(o, o.shut == null && hasX, o.shut == null && CUTS);
                if (g.isGameOver()) {
                    return;
                }
                count("judge:" + (o.shut == null ? hasX ? "x" : "open" : o.shut) + ">"
                        + (judged.startsWith("cut:") ? "cut:" + judged.substring(4).split("[:=]")[0] : judged));
                if (o.shut == null && outcome.equals("stood") && judged.equals("refused")) {
                    // the heuristic made the play and no play of the seat's own does, its bounds off: something the
                    // judge shares with the seat loses it, or the heuristic pays in a way the seat has no answer for
                    // (sampled: or the plays it takes were not among the sample)
                    count(judgedWhole ? "judge_blind" : "judge_blind_sampled");
                    if (judgedWhole && unsoundPrinted++ < 60) {
                        tell(g, "JUDGE_BLIND ", o.way.base, o.sa, "", "");
                    }
                }
                if (o.shut != null ? judged.equals("stood") : judged.equals("x_above") || judged.startsWith("cut:")) {
                    count("judge_unsound");
                    if (unsoundPrinted++ < 60) {
                        tell(g, "JUDGE_UNSOUND " + judged + " " + o.shut + " | ", o.way.base, o.sa, "", "");
                    }
                }
            }
            if (o.shut == null) {
                open++;
                // an open option the heuristic could not pay for, by why the bound did not close it
                if (outcome.equals("pay")) {
                    count("audit_open_unpaid:" + (o.pay == null ? "off" : o.pay.open == null ? "bound"
                            : o.pay.open));
                }
                if ((outcome.equals("pay") && o.pay != null && o.pay.open == null || outcome.equals("announce"))
                        && openPrinted++ < AUDIT_PRINT) {
                    tell(g, "OPEN_REFUSED " + outcome + " | ", o.way.base, o.sa, " | cost " + o.cost + bound(o)
                            + " reach " + (o.pay == null ? -1 : o.pay.reach), " | pool " + p.getManaPool().totalMana()
                            + " | untapped " + p.getCardsIn(ZoneType.Battlefield).stream()
                                    .filter(c -> !c.isTapped() && !c.getManaAbilities().isEmpty())
                                    .map(Card::getName).collect(Collectors.toList()));
                }
            }
            if (outcome.equals("stood")) {
                stood++;
                if (o.shut != null) {
                    unsound++;
                    if (unsoundPrinted++ < 60) {
                        tell(g, "UNSOUND " + o.shut + " | ", o.way.base, o.sa, " | cost " + o.cost + bound(o),
                                " | pool " + p.getManaPool().totalMana());
                    }
                }
            }
        }
        count("audit_asks");
        count(stood == 0 ? "audit_ask:nothing_stands" : "audit_ask:something_stands");
        count(open == 0 ? "audit_ask:nothing_open" : "audit_ask:something_open");
        if (stood == 0 && open > 0) {
            count("audit_ask:kept_from_forced");
        }
        if (unsound > 0) {
            count("audit_ask:unsound");
        }
    }

    private static String bound(V2Opt.Built o) {
        return " | need " + (o.pay == null ? -1 : o.pay.need) + " have " + (o.pay == null ? -1 : o.pay.have);
    }

    /** Prints a verdict of the audit on one line, which the proof scripts select by its first word: `what`, the card,
     *  the ability, `more`, the turn's place and `end`. */
    static void tell(Game g, String what, SpellAbility base, SpellAbility sa, String more, String end) {
        System.err.println("[v2-check] " + what + base.getHostCard() + " | "
                + V2Opt.trunc(String.valueOf(sa)).replace('\n', ' ') + more + " | turn "
                + g.getPhaseHandler().getTurn() + " " + g.getPhaseHandler().getPhase() + end);
    }

    /**
     * Judges an option its refusals just closed, with the game back at the mark. `exhausted` says that no
     * continuation is left, so a judged play that stands shows it unsound. `whole` is a truncation at the third
     * refused prefix and claims nothing, so what stands there is counted and is no fault. An exclusion that leaves
     * the option open (a payment called short) is not judged.
     */
    void auditClosure(Game g, V2Opt.Built opt, String shut) {
        if (V2Judge.PLANT != null) {
            count("planted:" + V2Judge.PLANT);
        }
        final long options = judgedOptions;
        final String judged = judgeAll(opt, false);
        judgedOptions = options;        // the seeds of the listing's audit are what they are without this
        if (g.isGameOver()) {
            return;
        }
        count("judge:closed_" + shut + ">" + judged);
        if (shut.equals("exhausted") && judged.equals("stood")) {
            count("judge_unsound");
            if (unsoundPrinted++ < 60) {
                tell(g, "JUDGE_UNSOUND stood closed_exhausted | ", opt.way.base, opt.sa, "", "");
            }
        }
    }

    /** One option played under a mark with the heuristic answering, read, and undone: "stood", or the callback
     *  the refusal followed ("pay", "tgt", "announce", "cost", "none", "other"), or "threw". */
    private String trial(Game g, Player p, V2Opt.Built opt) {
        AnvilUndo.enter();
        try {
            return tried(g, p, opt);
        } finally {
            AnvilUndo.leave();
        }
    }

    private String tried(Game g, Player p, V2Opt.Built opt) {
        return seat.aside(opt, "audit_mark_failed", V2Probe::enter, () -> {
            try {
                if (PlaySpellAbility.playSpellAbility(seat, p, opt.way.base)) {
                    return "stood";
                }
                if (seat.last == null) {
                    return "none";
                }
                String name = seat.last.substring(0, seat.last.indexOf('('));
                return name.equals("payManaCost") || name.equals("applyManaToCost") ? "pay"
                        : name.equals("chooseTargetsFor") ? "tgt"
                        : name.equals("announceRequirements") ? "announce"
                        : name.startsWith("cost:") ? "cost" : "other";
            } catch (V2Controller.Refused e) {
                return "other";
            } catch (RuntimeException e) {
                return V2Controller.beneath(e, V2Controller.Refused.class) != null ? "other" : "threw";
            }
        }, V2Probe::exit);
    }

    /** The seeded plays an option is judged under where its plays are too many to walk whole. */
    private static final int JUDGE_SEEDS = Integer.getInteger("anvil.v2.judge.seeds", 8);
    /** The most plays of an option that are walked in turn before it is sampled under seeds (O-201). */
    private static final int JUDGE_WALK = Integer.getInteger("anvil.v2.judge.walk", 64);
    /** Whether an option is also judged with the seat's own narrowings of what may pay left off (V2Judge.wide). */
    private static final boolean WIDE = Integer.getInteger("anvil.v2.judge.wide", 1) > 0;
    /** The audit of the cuts inside an action (O-197): each open option is judged as well, the bounds of its asks
     *  read and not applied. On wherever the audit is; -Danvil.v2.check.audit.cuts=0 turns it off. */
    private static final boolean CUTS = Integer.getInteger("anvil.v2.check.audit.cuts", 1) > 0;
    /** Whether a closure made after a refusal is judged (O-201): on wherever the audit is. A fork test sets it for its
     *  own board. */
    static boolean CLOSURES = AUDIT > 0 && CUTS;
    /** Whether the last option judged was walked whole. */
    private boolean judgedWhole;
    /** The options this seat has judged, which each option's seeds are mixed with. */
    private long judgedOptions;

    private String judgeAll(V2Opt.Built opt, boolean above) {
        return judgeAll(opt, above, false);
    }

    /**
     * Judges an option by the seat's own payment (O-187, O-197, O-201). The option is played in up to three passes:
     * with its X answered one past the top its bound read (`above`), plainly, and wide (the seat's own narrowings of
     * what may pay left off). A pass walks every answer of every ask in turn where that takes at most {@link
     * #JUDGE_WALK} plays. Where it takes more, the walk's plays share their first answers and are one corner of the
     * tree, so the pass is played again under as many seeds of this option's own, and {@link #JUDGE_SEEDS} more.
     *
     * "stood" where a play stood; "x_above" where one stood on the X past the top; and with `cuts`, where each play
     * reads the bounds of its asks without applying them, "cut:<what>" where a play stood with a cut answer standing
     * in it, and "cut:wide_only" where a wide play stood and no plain play did, the plain pass walked whole: the
     * seat's own payment cannot pay what the engine lets it pay, by something a narrowing took (the mana of a
     * source it does not offer, or what tapping or sacrificing for that source turns on). Each shows a closure or
     * a bound unsound, the first for an option the listing closed. A play that stands with no cut answer is no
     * verdict on an open option. Last, where a judged play stood and none of these spoke, the seat's own pass is
     * walked with its bounds applied: "cut:live_none" where it is the whole tree and no play of it stands.
     */
    private String judgeAll(V2Opt.Built opt, boolean above, boolean cuts) {
        final long salt = 0x5eedL + (++judgedOptions) * 0x9E3779B97F4A7C15L;
        final Map<String, Integer> tried = new TreeMap<>();
        final List<boolean[]> passes = new ArrayList<>();       // {the X past its top, wide}
        if (above) {
            passes.add(new boolean[] {true, false});
        }
        passes.add(new boolean[] {false, false});
        if (WIDE) {
            passes.add(new boolean[] {false, true});
        }
        int plays = 0;
        boolean whole = true;
        boolean plainWhole = false;
        boolean plainStood = false;
        boolean wideStood = false;
        String other = "refused";       // how a play ended that neither stood nor was refused
        String verdict = null;
        passes:
        for (int at = 0; at < passes.size(); at++) {
            final boolean[] pass = passes.get(at);
            final V2Judge.Walk walk = new V2Judge.Walk();
            boolean more = true;
            boolean stood = false;
            for (int n = 0; more && n < JUDGE_WALK; n++) {
                final String[] out = {"refused"};
                verdict = judgedPlay(opt, walk, pass[0], cuts, pass[1], out, tried);
                plays++;
                stood |= out[0].equals("stood");
                other = out[0].equals("stood") || out[0].equals("refused") ? other : out[0];
                if (verdict != null) {
                    break passes;
                }
                more = walk.next();
            }
            final boolean passWhole = !more && !walk.capped;
            for (int k = 0; more && k < JUDGE_WALK + JUDGE_SEEDS; k++) {
                final String[] out = {"refused"};
                verdict = judgedPlay(opt, V2Judge.seeded(salt + at * 0xBF58476D1CE4E5B9L + k * 0x94D049BB133111EBL),
                        pass[0], cuts, pass[1], out, tried);
                plays++;
                if (verdict != null) {
                    whole = false;
                    break passes;
                }
                stood |= out[0].equals("stood");
                other = out[0].equals("stood") || out[0].equals("refused") ? other : out[0];
            }
            whole &= passWhole;
            if (pass[1]) {
                wideStood = stood;
            } else {
                plainStood |= stood;
                plainWhole = pass[0] ? plainWhole : passWhole;
            }
        }
        if (verdict == null && cuts && wideStood && !plainStood) {
            if (plainWhole) {
                verdict = "cut:wide_only";
            } else {
                count("judge_wide_only_sampled");       // not shown: the plain pass was not the whole tree
            }
        }
        if (verdict == null && cuts && (plainStood || wideStood)) {
            // the seat's own pass, its bounds applied: where it is walked whole and never stands, a bound inside the
            // action lost the seat a move a judged play makes, by whatever road (a cut source's mana on the cost, or
            // what its cost or its tap turns on: Phyrexian Tower's sacrifice for Lys Alana Dignitary). It reads no
            // mana, so it does not rest on whose mana paid (O-201)
            final V2Judge.Walk walk = new V2Judge.Walk();
            boolean more = true;
            boolean stood = false;
            String live = null;
            for (int n = 0; more && !stood && n < JUDGE_WALK; n++) {
                V2Judge.collect(false);
                live = judge(opt, walk, false);
                plays++;
                if ("void".equals(live)) {
                    verdict = live;
                    break;
                }
                if (live.equals("threw")) {
                    count("judge_threw");
                }
                stood = live.equals("stood");
                more = walk.next();
            }
            if (verdict == null && !stood) {
                if (!more && !walk.capped) {
                    verdict = "cut:live_none";
                } else {
                    count("judge_live_none_sampled");       // not shown: the seat's pass was not the whole tree
                }
            }
        }
        if (!"void".equals(verdict)) {
            V2Frame.count(seat.getGame(), "judge_plays", plays);
            count(whole ? "judge_walked" : "judge_sampled");
            if (!whole && verdict == null && !plainStood && !wideStood) {
                count("judge_no_verdict");      // no play stood and the tree was not walked whole: nothing is shown
            }
            judgedWhole = whole;
            for (Map.Entry<String, Integer> e : tried.entrySet()) {
                V2Frame.count(seat.getGame(), "cut_tried:" + e.getKey(), e.getValue());
            }
        }
        return verdict != null ? verdict : plainStood || wideStood ? "stood" : other;
    }

    /** One play of {@link #judgeAll}: the verdict it settles, or null where the next play is to be made. */
    private String judgedPlay(V2Opt.Built opt, V2Judge.Pick base, boolean above, boolean cuts, boolean wide,
            String[] out, Map<String, Integer> tried) {
        final boolean[] took = {false};         // a value above the bound was answered (O-187)
        final boolean[] asked = {false};
        final V2Judge.Pick pick = !above ? base : new V2Judge.Pick() {
            @Override
            public List<Integer> pick(V2Ask a) {
                // the option's own X is the first X the play asks. A later one is a source's (Wizard's Rockets
                // paid for inside the payment), whose refusal the play can stand past, so it is left to the walk
                if (a.form.equals("number") && "X".equals(a.q) && !asked[0]) {
                    asked[0] = true;
                    if (a.boundHi >= 0 && a.boundHi + 1 <= a.hi) {
                        took[0] = true;
                        return List.of(a.boundHi + 1);
                    }
                }
                return base.pick(a);
            }

            @Override
            public void seen(V2Ask a) {
                base.seen(a);
            }
        };
        V2Judge.collect(cuts, wide);
        final String r;
        final String cut;
        try {
            r = judge(opt, pick);
            cut = V2Judge.cutTaken();
            for (String kind : V2Judge.cutsTried()) {
                tried.merge(kind, 1, Integer::sum);
            }
        } finally {
            V2Judge.collect(false);
        }
        if (r.equals("void")) {
            return r;
        }
        if (r.equals("threw")) {
            count("judge_threw");
        }
        if (r.equals("stood")) {
            if (took[0]) {
                return "x_above";
            }
            if (cuts && cut != null) {
                return "cut:" + cut;
            }
            if (!cuts) {
                return "stood";
            }
            out[0] = "stood";
            return null;
        }
        if (!r.equals("refused") && !out[0].equals("stood")) {
            out[0] = r;
        }
        return null;
    }

    /**
     * One judged play of `opt`: the game is marked, the option is played through the engine's own procedure with the
     * seat's own procedures answering and `pick` answering each of the seat's asks, every bound of the listing and the
     * asks off, and the game is put back. Nothing of it is written or counted. "stood", "refused", "stop" (an ask had
     * no answer the seat could give), "threw", or "void" where the game could not be put back.
     */
    String judge(V2Opt.Built opt, V2Judge.Pick pick) {
        return judge(opt, pick, true);
    }

    /** `free`: every bound off, as the judge plays; off, the play is the seat's as the bounds make it, quiet and put
     *  back all the same (what a fork test reads the bounds' asks by). */
    String judge(V2Opt.Built opt, V2Judge.Pick pick, boolean free) {
        AnvilUndo.enter();
        try {
            return judgeOnce(opt, pick, free);
        } finally {
            AnvilUndo.leave();
        }
    }

    private String judgeOnce(V2Opt.Built opt, V2Judge.Pick pick, boolean free) {
        judged = null;
        return seat.aside(opt, "judge_mark_failed", () -> {
            V2Judge.enter(free);
            seat.asks.judge = pick;
        }, () -> {
            String out;
            try {
                out = PlaySpellAbility.playSpellAbility(seat, seat.getPlayer(), opt.way.base) ? "stood" : "refused";
                judged = out + " after " + seat.last;
            } catch (V2Judge.Stop e) {
                out = "stop";
                judged = "stop: " + e.getMessage();
            } catch (V2Controller.Refused e) {
                out = "refused";
                judged = "refused: " + e.getMessage();
            } catch (RuntimeException e) {
                out = V2Controller.beneath(e, V2Controller.Refused.class) != null ? "refused"
                        : V2Controller.beneath(e, V2Judge.Stop.class) != null ? "stop" : "threw";
                judged = out + ": " + e;
            }
            return out;
        }, () -> {
            seat.asks.judge = null;
            V2Judge.exit(free);
        });
    }

    /** What ended the last judged play, for a reader of a judge's verdict. */
    String judged;
}
