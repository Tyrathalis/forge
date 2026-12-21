package forge.ai.anvil;

import forge.card.mana.ManaCost;
import forge.game.Game;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/**
 * Anvil M9 D3 (§3c): census telemetry-only mode for the payment surface
 * (m9-payment-surface-spec.md §8). When enabled, every in-scope
 * payManaCost window runs class enumeration and the census record carries
 * the flag telemetry (classes/conseq/trunc/atoms) — no bridging, heuristic
 * play unchanged in policy. This is the pre-training consequential-rate
 * read the spec owes.
 *
 * Trajectory note: enumeration calls setActivatingPlayer/canPlay like the
 * obs option scan does, so telemetry mode is trajectory-perturbing the
 * same way -obs is (observation-schema-v1 finding) — replay only under
 * the same flag configuration; runs pin it.
 */
public final class PaymentTelemetry {

    /** Set once per worker JVM from the AnvilRun -paytelemetry flag. */
    public static volatile boolean enabled = false;

    private PaymentTelemetry() {
    }

    /** The census record for payManaCost — the generated controller routes
     *  through here (generator REC_OVERRIDES) so the generated file stays
     *  logic-free. Off-mode emits the record unchanged.
     */
    public static void rec(Game g, Player p, ManaCost toPay, SpellAbility sa, String prompt, boolean effect) {
        // Cousins hygiene (2026-08-28): a certify-armed cousin directive is
        // consumed inside its own window's super auto-pay; any arm still
        // standing at the NEXT window's entry is stale by construction.
        CousinDirective.disarm(p);
        if (enabled && !effect && toPay != null && !toPay.isZero()) {
            try {
                // cost-modified windows: out-of-scope v1 (spec §12b) — the
                // raw toPay diverges from what auto actually pays, so goal
                // enumeration would target the wrong cost. Counted, never
                // enumerated. Zero-plan records WITHOUT this kv are the
                // static detector's measured leak (the read's backstop).
                if (PaymentEnumerator.costModified(sa)) {
                    Census.rec(g, p, "payManaCost", "sa", Census.str(sa), "prompt", prompt,
                            "effect", effect, "costmod", true);
                    return;
                }
                PaymentEnumerator.Result r = PaymentEnumerator.enumerate(p, sa, toPay);
                boolean auto = PaymentEnumerator.autoPayable(p, sa, toPay, effect);
                boolean forced = r.planCount >= 1 && !auto;
                Census.rec(g, p, "payManaCost", "sa", Census.str(sa), "prompt", prompt, "effect", effect,
                        "goals", r.options.size(), "plans", r.planCount,
                        "conseq", PaymentEnumerator.consequential(r, auto),
                        "forced", forced,
                        "trunc", r.goalCapHit, "nodecap", r.nodeCapHit,
                        "atoms", r.atomCount, "srcclasses", r.sourceClassCount,
                        "nodes", r.nodesVisited);
                return;
            } catch (Exception e) {
                // telemetry must never kill a game — the failure is itself
                // telemetry (an enumeration gap the executor genre would
                // have adjudicated); loud in the record, quiet in the game.
                Census.rec(g, p, "payManaCost", "sa", Census.str(sa), "prompt", prompt, "effect", effect,
                        "enumerr", e.getClass().getSimpleName());
                return;
            }
        }
        // M11 mining-rung finding (m11-routing-probes-spec.md): 61% of
        // effect=true rows carried an empty sa string — host card + api
        // make the fallthrough row attributable. Record-only; no behavior.
        Census.rec(g, p, "payManaCost", plainKey(sa, prompt, effect));
    }

    /** The key-values of the record's plain row: the row of every payment while the telemetry is off, which
     *  v2's seat counts its loop by (interface version 6, point 7; v2 does not run with the telemetry on). */
    public static Object[] plainKey(SpellAbility sa, String prompt, boolean effect) {
        String src = null;
        String api = null;
        try {
            if (sa != null && sa.getHostCard() != null) {
                src = sa.getHostCard().getName();
            }
            if (sa != null && sa.getApi() != null) {
                api = sa.getApi().toString();
            }
        } catch (Exception ignored) {
        }
        return new Object[] {"sa", Census.str(sa), "prompt", prompt, "effect", effect, "src", src, "api", api};
    }
}
