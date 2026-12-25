package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import forge.game.Game;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The hidden-card tracker of the v2 frame writer (Anvil's
 * docs/design/v2-interface.md, "What a seat knows of hidden cards"). For each
 * card and each seat it holds whether the seat can point at the card now
 * (tracked), whether it knows which card it is (knows), and how often it has
 * lost sight of it (sg). It only reads the game.
 *
 * <p>It does not trust the event bus for moves: it keeps a mirror of every
 * walked zone and finds the moves by comparing the mirror with the game, at
 * every bus event but the zone's own (which the engine posts with the card in
 * no zone) and at every record (detect). What a move does to a seat's
 * knowledge is worked out when the next record is written (resolve), because
 * the engine exiles a card and only then turns it face down: read at the
 * move's own event, the card would look public.
 *
 * <p>A library's shape is public: every seat sees a card leave or arrive at
 * its top or its bottom, so a seat that knows a library card's place keeps it
 * through such moves. It loses the place at a shuffle, at an arrangement
 * another seat made, at a random order, and at a move in the middle of the
 * library that it cannot name.
 *
 * <p>Where the tracker cannot tell, it drops knowledge. A seat is never given
 * a card it could not have followed; it may lose one a player would keep.
 */
final class V2Know {
    static final ZoneType[] ZONES = {
            ZoneType.Library, ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard,
            ZoneType.Exile, ZoneType.Command, ZoneType.Merged,     // the cards of a permanent beneath its first
    };
    private static final int TOP = 0, BOTTOM = 1, MIDDLE = 2;

    /** A part of a held event that is written once the tracker has caught up with the moment of the event. */
    interface Late {
        void write(StringBuilder sb, V2Know k);
    }

    /** A card a held event names, with the name it showed when the event was posted (null: the tracker had not met
     *  it) and with more fields inside the reference's braces. */
    static final class Ref implements Late {
        final int id;
        final String name;
        final Object more;      // a String or a Late, each beginning with a comma; null: none

        Ref(int id, String name, Object more) {
            this.id = id;
            this.name = name;
            this.more = more;
        }

        String more(V2Know k) {
            if (!(more instanceof Late)) {
                return (String) more;
            }
            final StringBuilder sb = new StringBuilder();
            ((Late) more).write(sb, k);
            return sb.toString();
        }

        @Override
        public void write(StringBuilder sb, V2Know k) {
            k.ref(sb, id, name, more(k));
        }

        /** What a member of a collection with no order of its own is put in order by (V2Bus). */
        @Override
        public String toString() {
            return id + String.valueOf(more);
        }
    }

    static final class K {
        final int id;
        String name;           // its name when it was first met: what its owner's deck calls it
        String now;            // the name it shows now, or showed when it was last in a zone (nameOf)
        int owner = -1;
        boolean deck;          // a card of its owner's deck (never a token or a copy)
        boolean seen;          // it has stood in a walked zone
        int tracked;           // bit s: seat s can point at this card now
        int knows;             // bit s: and knows which card it is
        final int[] sg;        // seat s lost sight of it this many times
        // the mirror: where detect last saw it
        ZoneType zone;
        int zowner = -1;
        int index = -1;
        int ctrl = -1;
        boolean fd;
        Card card;
        long stamp = -1;       // the engine's time stamp of the object it was then: a new one at each change of zone
        // where resolve has brought it
        ZoneType rzone;
        int rzowner = -1;
        /** The public zone it left for no zone at all: a token that ceased to exist, a card between two zones. The
         *  seats that knew it still do, since nothing hid it. Null while it stands in a zone. */
        ZoneType goneFrom;
        boolean away;           // and a frame has shown the game without it since: what comes back is a new object
        /** What the seats knew of it as it left a public zone for a library; null before it ever did. */
        Past past;
        boolean pastBatch;      // and the effect of that move put other cards into a library too
        int pastSeats = -1;     // the seats that move is told to: an ask came before the effect was done (shut())
        boolean mixedIn;        // it entered face down among cards shuffled with it, and has not moved since
        boolean pastMove;       // `past` is of its last move, and its library has not been shuffled since

        K(int id, int seats) {
            this.id = id;
            this.sg = new int[seats];
        }
    }

    /**
     * A public object that was put into a library (interface version 7, point 3): what the seats knew of it as it
     * left. The library hides the card from then on, but which card was put there was seen by all. It is read for
     * the events of that move, and for a cause that names that very object by the engine's time stamp, and never for
     * the card as it is after. A reference written from it always carries `sg`, so that a reader does not take the
     * object that left for the hidden card it has become. It is never changed once made.
     */
    private static final class Past {
        String name;
        int tracked;
        int knows;
        int[] sg;
        long left;      // the stamp of the object that left
        long put;       // and of the card it was in the library
    }

    /** The cards a seat has chosen out of a library that the resolving ability puts back in a known place after a
     *  shuffle (interface version 7, point 3). */
    private static final class Placing {
        int seat;
        Set<Integer> ids;
        SpellAbility by;
    }

    /** The public cards the resolving ability has put into libraries so far, and not shuffled since. It can put them
     *  there with an ask in between. Never changed once set. */
    private static final class Put {
        SpellAbility by;
        boolean shut;           // an ask came between two of them (shut())
        final List<Item> of = new ArrayList<>();
    }

    /** The cards a seat was asked to order while this ability resolved, each with that seat (two owners are asked one
     *  after the other, and the cards move after both). Never changed once set. */
    private static final class Orders {
        SpellAbility by;
        final Map<Integer, Integer> of = new HashMap<>();
    }

    /** An event with its fields written, held until the order of the events is settled ({@link #settle}). */
    private static final class Out {
        V2Frame.PendingEvent ev;
        String text;
        Item moved;         // the move of `many` or `shut` it is an event of; null: another event
        boolean cut;        // a shuffle, or a card leaves a library: what stands before it and after it is not mixed
        Map<Integer, String> about;     // the cards an event of ASIDE names, each as it is written
    }

    private static final class Item {
        // a move
        K k;
        String fromName;            // the name it showed in the place it left
        String toName;              // and in the place it came to; null: it came to none
        long fromStamp, toStamp;    // the engine's stamps of the object that left and of the one that arrived
        int placer = -1;            // the seat that chose this card for the place it took in the library
        ZoneType fromZone, toZone;
        int fromOwner, toOwner;
        boolean fromFd;
        int outClass, inClass;      // TOP / BOTTOM / MIDDLE for a library end
        boolean random;             // the effect puts its cards in a random order
        boolean mixed;              // the effect shuffled its cards face down before they entered (mixing())
        int arranger = -1;          // the seat that chose the place, if one did
        int orderer = -1;           // the seat that was asked for this card's place in an order of several (Orders)
        SpellAbility by;            // the ability that was resolving
        ZoneType came;              // the zone the card came from, also where it stood in none for a moment (findMany)
        String effect;              // the outermost effect that was at work as the card entered a library (effect())
        boolean shut;               // the move is told to no seat but the one that ordered it (shut())
        boolean many;               // its effect puts other cards into a library too (interface version 7, point 3)
        Past past;                  // what was known of the card as it left a public zone for a library; else null
        boolean either;             // none of the library's cards was there before the effect: it is at both its ends
        boolean token;              // a token, which is in the library for a moment only
        // cards of one library that changed places among themselves
        List<K> window;
        K placed;                   // the one card of the window that moved, where `placer` chose it
        // a shuffle
        int shuffled = -1;
        // a showing
        int viewer = -1;
        List<K> shown;
        boolean place;              // the viewer also learns where the cards are
        // an event to write once knowledge is brought up to it
        V2Frame.PendingEvent ev;
    }

    private final Game g;
    private final List<Player> seats;
    private final int n;
    private final int all;
    private final Map<Integer, K> cards = new HashMap<>();
    private final List<Item> queue = new ArrayList<>();
    /** The names of the cards whose moves the held zone events are of, as each arrived. */
    private final Map<Integer, String> arrived = new HashMap<>();
    private final List<List<Integer>> libMirror = new ArrayList<>();
    /** [seat][owner]: name to the most copies the seat has had placed at one time. */
    private final List<List<Map<String, Integer>>> most = new ArrayList<>();
    private final List<Map<String, Integer>> deck = new ArrayList<>();
    private final int[] deckSize;
    private boolean deckRead;
    private int arranger = -1;
    private Placing placing;
    private Put put;
    private Orders orders;
    private Counts counts = new Counts();

    V2Know(Game g) {
        this.g = g;
        this.seats = new ArrayList<>(g.getRegisteredPlayers());
        this.n = seats.size();
        this.all = (1 << n) - 1;
        this.deckSize = new int[n];
        for (int s = 0; s < n; s++) {
            libMirror.add(new ArrayList<>());
            deck.add(new TreeMap<>());
            List<Map<String, Integer>> row = new ArrayList<>();
            for (int o = 0; o < n; o++) {
                row.add(new HashMap<>());
            }
            most.add(row);
        }
    }

    /** What is counted for the end record. An undo takes back what the undone play counted. */
    private static final class Counts implements Cloneable {
        int lostShuffle, lostHand, lostLibrary, lostArranged, lostMixed, limbo, moves;

        Counts copy() {
            try {
                return (Counts) clone();
            } catch (CloneNotSupportedException e) {
                throw new AssertionError(e);
            }
        }
    }

    /** What the tracker holds, copied: taken with a mark of the game, when nothing is queued. */
    static final class Saved {
        final Map<Integer, K> cards = new HashMap<>();
        final List<List<Integer>> libMirror = new ArrayList<>();
        final List<List<Map<String, Integer>>> most = new ArrayList<>();
        final List<Map<String, Integer>> deck = new ArrayList<>();
        int[] deckSize;
        boolean deckRead;
        int arranger;
        Placing placing;        // never changed once it is set
        Put put;                // nor this
        Orders orders;          // nor this
        Counts counts;
    }

    private static K copy(K k) {
        K c = new K(k.id, k.sg.length);
        c.name = k.name;
        c.now = k.now;
        c.stamp = k.stamp;
        c.goneFrom = k.goneFrom;
        c.away = k.away;
        c.past = k.past;
        c.pastMove = k.pastMove;
        c.pastBatch = k.pastBatch;
        c.pastSeats = k.pastSeats;
        c.mixedIn = k.mixedIn;
        c.owner = k.owner;
        c.deck = k.deck;
        c.seen = k.seen;
        c.tracked = k.tracked;
        c.knows = k.knows;
        System.arraycopy(k.sg, 0, c.sg, 0, k.sg.length);
        c.zone = k.zone;
        c.zowner = k.zowner;
        c.index = k.index;
        c.ctrl = k.ctrl;
        c.fd = k.fd;
        c.card = k.card;
        c.rzone = k.rzone;
        c.rzowner = k.rzowner;
        return c;
    }

    private static void copy(Map<Integer, K> from, List<List<Integer>> lib, List<List<Map<String, Integer>>> most,
            List<Map<String, Integer>> deck, Map<Integer, K> toCards, List<List<Integer>> toLib,
            List<List<Map<String, Integer>>> toMost, List<Map<String, Integer>> toDeck) {
        toCards.clear();
        for (Map.Entry<Integer, K> e : from.entrySet()) {
            toCards.put(e.getKey(), copy(e.getValue()));
        }
        toLib.clear();
        for (List<Integer> l : lib) {
            toLib.add(new ArrayList<>(l));
        }
        toMost.clear();
        for (List<Map<String, Integer>> row : most) {
            List<Map<String, Integer>> r = new ArrayList<>();
            for (Map<String, Integer> m : row) {
                r.add(new HashMap<>(m));
            }
            toMost.add(r);
        }
        toDeck.clear();
        for (Map<String, Integer> m : deck) {
            toDeck.add(new TreeMap<>(m));
        }
    }

    /** Null when something is queued: the caller flushes first. */
    Saved save() {
        if (!queue.isEmpty()) {
            return null;
        }
        Saved sv = new Saved();
        copy(cards, libMirror, most, deck, sv.cards, sv.libMirror, sv.most, sv.deck);
        sv.deckSize = deckSize.clone();
        sv.deckRead = deckRead;
        sv.arranger = arranger;
        sv.placing = placing;
        sv.put = put;
        sv.orders = orders;
        sv.counts = counts.copy();
        return sv;
    }

    /** Puts the tracker back as it was saved: the game has been put back to the same moment, and what the
     *  seats saw since has not happened. */
    void restore(Saved sv) {
        queue.clear();
        copy(sv.cards, sv.libMirror, sv.most, sv.deck, cards, libMirror, most, deck);
        System.arraycopy(sv.deckSize, 0, deckSize, 0, deckSize.length);
        deckRead = sv.deckRead;
        arranger = sv.arranger;
        put = sv.put;
        orders = sv.orders;
        counts = sv.counts.copy();
        placing = sv.placing;   // a recorded seat's replay marks the game while an ability resolves
    }

    int seatOf(Player p) {
        return p == null ? -1 : seats.indexOf(p);
    }

    // ------------------------------------------------------------------
    // the commanders of the game

    /** A commander's card id to its owner's seat and its place in the owner's `cmd` list of the game record
     *  (V2Frame.startGame writes that list from the registered player's commanders, in their order). Read once,
     *  when the engine has made the cards, and never again: a card keeps its id wherever it moves and whatever it
     *  becomes, and a card that an effect makes a commander later is in no seat's list. It is no part of what a
     *  mark saves, since an undo does not change which cards the game began with. */
    private final Map<Integer, int[]> commanders = new HashMap<>();
    private boolean commandersRead;

    /** Reads the commanders once the engine has made their cards (it makes them after the frame begins). */
    void readCommanders() {
        if (commandersRead) {
            return;
        }
        Map<Integer, int[]> found = new HashMap<>();
        for (int o = 0; o < n; o++) {
            forge.game.player.RegisteredPlayer rp = seats.get(o).getRegisteredPlayer();
            List<forge.item.PaperCard> named = rp == null ? List.of() : rp.getCommanders();
            if (named.isEmpty()) {
                continue;
            }
            List<Card> made = new ArrayList<>(seats.get(o).getCommanders());
            if (made.isEmpty()) {
                return;         // not made yet: read at a later observation
            }
            boolean[] used = new boolean[made.size()];
            for (int k = 0; k < named.size(); k++) {
                // the engine makes them in the list's order; a name is checked so that a list an effect has
                // changed since is still read by what each card is
                int at = -1;
                for (int pass = 0; pass < 2 && at < 0; pass++) {
                    for (int i = pass == 0 ? k : 0; i < (pass == 0 ? Math.min(k + 1, made.size()) : made.size()); i++) {
                        Card c = made.get(i);
                        if (!used[i] && c.getPaperCard() != null
                                && c.getPaperCard().getName().equals(named.get(k).getName())) {
                            at = i;
                            break;
                        }
                    }
                }
                if (at >= 0) {
                    used[at] = true;
                    found.put(made.get(at).getId(), new int[] {o, k});
                }
            }
        }
        commanders.putAll(found);
        commandersRead = true;
    }

    /** The seat that owns a commander and its place among that seat's commanders in the game record; null for a
     *  card that is no commander the game began with. */
    int[] commander(Card c) {
        readCommanders();
        return c == null ? null : commanders.get(c.getId());
    }

    K of(int id) {
        return cards.get(id);
    }

    int all() {
        return all;
    }

    /**
     * A card's name, the one name every record gives it (interface version 7, point 1): the name of the face that is
     * up. A transformed card, an adventure on the stack and a Room with one door open show their face's name; a copy
     * shows the copied one. The engine names an effect, an adventure and the like after its source with the
     * source's engine id in brackets ("Siphon Insight (177)'s Effect"), and a static effect after the id of the
     * ability that made it ("Static Effect #5548", GameAction), which counts every ability the process has made
     * and so differs between two launches of one game; no name written holds either.
     *
     * <p>A face-down card's is its own, which only a seat that knows the card is given. A Room with no door open has
     * no name by rule, and its card is still in plain sight: it is given its card's.
     */
    static String nameOf(Card c) {
        final forge.card.CardStateName face = c.getCurrentStateName();
        final String n;
        if (copyOrClone(c)) {
            // what it copies, or what an effect has since named it (Witness Protection on a copy of a face-down
            // card): its paper card is the card it was made from, which can be hidden (Neon's review of the build of
            // version 6, N1 and N3). A copy of a face-down object copies its face-down characteristics and has no
            // name (rule 708.2b): interface version 6, point 4
            n = c.getName();
        } else if (!c.isFaceDown() && face != forge.card.CardStateName.EmptyRoom
                && (face != forge.card.CardStateName.Original || otherState(c))) {
            n = c.getCurrentState().getName();
        } else {
            n = c.getPaperCard() != null ? c.getPaperCard().getName() : c.getName();
        }
        // the pattern is matched only where it can match: the tracker reads every card's name at every event
        return n == null || n.indexOf('(') < 0 && n.indexOf('#') < 0 ? n : ENGINE_ID.matcher(n).replaceAll("");
    }

    /** Whether a card's present characteristics are not the ones it was printed with but a set an effect laid over
     *  them: a mutated permanent's, a prototyped spell's. Not of a face-down card. */
    static boolean otherState(Card c) {
        return c.getCurrentState() != c.getOriginalState(c.getCurrentStateName());
    }

    /** A face-up copy of a spell or a permanent, or a card that copies another (Clone). */
    static boolean copyOrClone(Card c) {
        return !c.isFaceDown() && (c.isCopiedSpell() || c.getCopiedPermanent() != null || c.isCloned());
    }

    /** An engine id in a name: a card's in brackets, or the ability's after "Static Effect". */
    static final java.util.regex.Pattern ENGINE_ID =
            java.util.regex.Pattern.compile(" ?\\(\\d+\\)|(?<=Static Effect) #\\d+");

    // ------------------------------------------------------------------
    // detect: find the moves since the last look

    /** The seat whose answer places cards in a library (a scry, a surveil, an
     *  order), until the next ask: the moves that follow are its own. */
    void arranger(int seat) {
        arranger = seat;
    }

    /** The seat has been asked to put these cards in an order. */
    void ordered(int seat, Iterable<Card> asked) {
        arranger = seat;
        final Orders o = new Orders();
        o.by = resolving();
        if (o.by == null) {
            return;
        }
        if (orders != null && orders.by == o.by) {
            o.of.putAll(orders.of);
        }
        for (Card c : asked) {
            o.of.put(c.getId(), seat);
        }
        orders = o;
    }

    void detect() {
        detect(-1);
    }

    /** shuffledOwner: a library the engine has just shuffled, whose new order is the shuffle's and no arrangement. */
    void detect(int shuffledOwner) {
        if (V2Frame.SKIP.contains("know")) {
            return;
        }
        Map<Integer, Object[]> now = new HashMap<>();
        List<List<Integer>> libs = new ArrayList<>();
        for (int o = 0; o < n; o++) {
            libs.add(new ArrayList<>());
        }
        int si = 0;
        for (Card c : g.getCardsIn(ZoneType.Stack)) {
            now.put(c.getId(), new Object[] {ZoneType.Stack, -1, si++, c});
        }
        for (ZoneType z : ZONES) {
            for (int o = 0; o < n; o++) {
                int i = 0;
                // with the permanents that are phased out: such a card is still where it was, and a seat that
                // knew it has not lost it. The observation walks the same cards and marks such a one `ph`
                // (V2Snap; interface version 5, point 6).
                for (Card c : seats.get(o).getCardsIn(z, false)) {
                    now.put(c.getId(), new Object[] {z, o, i, c});
                    if (z == ZoneType.Library) {
                        libs.get(o).add(c.getId());
                    }
                    i++;
                }
            }
        }
        boolean random = randomOrder();
        mixedNow = mixing();
        byNow = resolving();
        List<Item> found = new ArrayList<>();
        for (K k : cards.values()) {
            Object[] loc = now.get(k.id);
            if (k.zone == null && loc == null) {
                continue;
            }
            if (loc == null) {
                found.add(move(k, null, null, -1, libs, random));
            } else if (k.zone != loc[0] || k.zowner != (Integer) loc[1]) {
                if (k.zone == null && k.seen && k.deck) {
                    counts.limbo++;
                }
                found.add(move(k, (Card) loc[3], (ZoneType) loc[0], (Integer) loc[1], libs, random));
            }
        }
        for (Map.Entry<Integer, Object[]> e : now.entrySet()) {
            if (!cards.containsKey(e.getKey())) {
                Card c = (Card) e.getValue()[3];
                K k = new K(c.getId(), n);
                k.name = nameOf(c);
                k.now = k.name;
                k.owner = seatOf(c.getOwner());
                cards.put(k.id, k);
                found.add(move(k, c, (ZoneType) e.getValue()[0], (Integer) e.getValue()[1], libs, random));
            }
        }
        found.sort((a, b) -> a.k.id - b.k.id);
        counts.moves += found.size();
        queue.addAll(found);
        // cards that stayed in a library and changed places among themselves
        for (int o = 0; o < n; o++) {
            List<Integer> a = new ArrayList<>(libMirror.get(o));
            List<Integer> b = new ArrayList<>(libs.get(o));
            Set<Integer> inA = new HashSet<>(a);
            Set<Integer> inB = new HashSet<>(b);
            a.removeIf(x -> !inB.contains(x));
            b.removeIf(x -> !inA.contains(x));
            if (a.equals(b) || o == shuffledOwner) {
                continue;
            }
            int lo = 0;
            int hi = b.size() - 1;
            while (lo < hi && a.get(lo).equals(b.get(lo))) {
                lo++;
            }
            while (hi > lo && a.get(hi).equals(b.get(hi))) {
                hi--;
            }
            Item it = new Item();
            it.window = new ArrayList<>();
            for (int i = lo; i <= hi; i++) {
                it.window.add(cards.get(b.get(i)));
            }
            it.arranger = arranger;
            it.random = random;
            for (K k : it.window) {
                if (placer(k.id, random) >= 0 && lifted(a, b, k.id)) {
                    it.placed = k;
                    it.placer = placing.seat;
                    break;
                }
            }
            queue.add(it);
        }
        // the mirror takes the game's state
        for (K k : cards.values()) {
            Object[] loc = now.get(k.id);
            if (loc == null) {
                k.zone = null;
                k.zowner = -1;
                k.index = -1;
                k.card = null;
            } else {
                boolean wasFd = k.fd && k.zone == ZoneType.Exile;
                k.zone = (ZoneType) loc[0];
                k.zowner = (Integer) loc[1];
                k.index = (Integer) loc[2];
                k.card = (Card) loc[3];
                k.now = nameOf(k.card);
                k.stamp = k.card.getGameTimestamp();
                k.seen = true;
                // a play effect turns a face-down exiled card face up while its controller decides, and down again
                // if it is not played (PlayEffect): the moment discloses it to no seat (interface version 6, point 4)
                k.fd = k.card.isFaceDown() || wasFd && k.zone == ZoneType.Exile && playResolving();
                if (k.mixedIn && !k.fd) {
                    k.mixedIn = false;          // turned up, it is a card all see
                    V2Frame.count(g, "order_mixed_turned_up");
                }
                if (k.fd && !k.card.isFaceDown()) {
                    V2Frame.count(g, "fd_play_window");
                }
                k.ctrl = seatOf(k.card.getController());
                if (k.owner < 0) {
                    k.owner = seatOf(k.card.getOwner());
                }
            }
        }
        for (int o = 0; o < n; o++) {
            libMirror.set(o, libs.get(o));
        }
    }

    /** The engine puts these cards, which a seat chose out of a library, back into it once it has been shuffled. */
    void placing(int seat, Iterable<Card> chosen) {
        final SpellAbility by = resolving();
        final Placing p = new Placing();
        p.seat = seat;
        p.by = by;
        p.ids = new HashSet<>();
        if (placing != null && placing.by == by && placing.seat == seat) {
            p.ids.addAll(placing.ids);      // the engine asks for several cards one at a time
        }
        placing = null;
        for (Card c : chosen) {
            if (c != null) {
                p.ids.add(c.getId());
            }
        }
        if (by != null && !p.ids.isEmpty()) {
            placing = p;
        }
    }

    /** The engine has moved a card within its library. Where a seat chose it for that place, it knows where it is, also
     *  where the shuffle had happened to leave the card there and no order changed. */
    void placed(int id) {
        final K k = cards.get(id);
        final int seat = k == null || k.zone != ZoneType.Library ? -1 : placer(id, randomOrder());
        if (seat >= 0) {
            final Item it = new Item();
            it.window = List.of();
            it.placed = k;
            it.placer = seat;
            queue.add(it);
        }
    }

    /** The ability that is resolving; null where none is. */
    private SpellAbility resolving() {
        try {
            return g.getStack().isResolving() ? g.getStack().peekAbility() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The seat that chose this card for the place the resolving ability puts it in, -1 where none did. Of several
     *  cards the seat knows the places only if it was asked their order. */
    private int placer(int id, boolean random) {
        if (placing == null || random || !placing.ids.contains(id) || placing.by != resolving()) {
            return -1;
        }
        return placing.ids.size() == 1 || arranger == placing.seat ? placing.seat : -1;
    }

    /** Whether one library order is the other with the one card moved, and nothing else. */
    private static boolean lifted(List<Integer> a, List<Integer> b, int id) {
        final List<Integer> x = new ArrayList<>(a);
        final List<Integer> y = new ArrayList<>(b);
        x.remove((Integer) id);
        y.remove((Integer) id);
        return x.equals(y);
    }

    private Item move(K k, Card there, ZoneType to, int toOwner, List<List<Integer>> libs, boolean random) {
        Item it = new Item();
        it.mixed = mixedNow;
        it.by = byNow;
        it.effect = to == ZoneType.Library && byNow != null ? effect() : null;
        it.orderer = random || byNow == null || orders == null || orders.by != byNow ? -1 : orders.of.getOrDefault(k.id, -1);
        it.k = k;
        it.fromZone = k.zone;
        it.fromOwner = k.zowner;
        it.fromFd = k.fd;
        it.fromName = k.now;
        it.toName = there == null ? null : nameOf(there);
        it.fromStamp = k.stamp;
        it.toStamp = there == null ? -1 : there.getGameTimestamp();
        it.toZone = to;
        it.toOwner = toOwner;
        it.random = random;
        it.arranger = arranger;
        it.outClass = MIDDLE;
        it.inClass = MIDDLE;
        if (k.zone == ZoneType.Library) {
            List<Integer> old = libMirror.get(k.zowner);
            it.outClass = edge(old, old.indexOf(k.id), libs.get(k.zowner));
        }
        if (to == ZoneType.Library) {
            List<Integer> nowLib = libs.get(toOwner);
            it.inClass = edge(nowLib, nowLib.indexOf(k.id), libMirror.get(toOwner));
            it.either = java.util.Collections.disjoint(nowLib, libMirror.get(toOwner));
            it.token = there != null && there.isToken();
            it.placer = placer(k.id, random);
        }
        return it;
    }

    /** TOP when no card above place i of `list` is in `other` (so cards that
     *  leave or arrive together at one end all count as that end), BOTTOM
     *  likewise from below, else MIDDLE. */
    private static int edge(List<Integer> list, int i, List<Integer> other) {
        if (i < 0) {
            return MIDDLE;
        }
        Set<Integer> o = new HashSet<>(other);
        boolean top = true;
        for (int j = 0; j < i && top; j++) {
            top = !o.contains(list.get(j));
        }
        if (top) {
            return TOP;
        }
        boolean bottom = true;
        for (int j = i + 1; j < list.size() && bottom; j++) {
            bottom = !o.contains(list.get(j));
        }
        return bottom ? BOTTOM : MIDDLE;
    }

    /** Whether a play effect is resolving (PlayEffect), which turns a face-down exiled card face up for a moment. */
    /** Whether `sa` or an ability it may go on to, its sub-ability or an additional one (TwoPiles' UnchosenPile),
     *  plays a card (Neon's review of the build, N5). */
    private static boolean plays(SpellAbility sa, int depth) {
        for (; sa != null && depth < 32; sa = sa.getSubAbility(), depth++) {
            if (sa.getApi() == ApiType.Play) {
                return true;
            }
            for (SpellAbility more : sa.getAdditionalAbilities().values()) {
                if (plays(more, depth + 1)) {
                    return true;
                }
            }
            for (java.util.List<? extends SpellAbility> list : sa.getAdditionalAbilityLists().values()) {
                for (SpellAbility more : list) {
                    if (plays(more, depth + 1)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean playResolving() {
        try {
            if (!g.getStack().isResolving()) {
                return false;
            }
            return plays(g.getStack().peekAbility(), 0);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Whether the effect that is resolving shuffles cards face down before they enter (a manifest or a cloak with
     *  Shuffle: Ghastly Conscription, Jeskai Infiltrator), so that no seat can tell which card went where. */
    private boolean mixedNow;
    private SpellAbility byNow;

    private boolean mixing() {
        try {
            if (!g.getStack().isResolving()) {
                return false;
            }
            for (SpellAbility sa = g.getStack().peekAbility(); sa != null; sa = sa.getSubAbility()) {
                if (sa.hasParam("Shuffle") && (sa.getApi() == ApiType.Manifest || sa.getApi() == ApiType.Cloak
                        || sa.getApi() == ApiType.ManifestDread)) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    /** Whether the effect that is resolving puts cards down in an order no seat chose. */
    private boolean randomOrder() {
        try {
            if (!g.getStack().isResolving()) {
                return false;
            }
            for (SpellAbility sa = g.getStack().peekAbility(); sa != null; sa = sa.getSubAbility()) {
                if (sa.hasParam("RestRandomOrder") || sa.hasParam("RandomOrder") || sa.hasParam("ShuffleChangedPile")
                        || sa.hasParam("RevealRandomOrder") || sa.hasParam("AtRandom")
                        || sa.getApi() == ApiType.Manifest || sa.getApi() == ApiType.Cloak
                        || sa.getApi() == ApiType.Discover || sa.getApi() == ApiType.ManifestDread) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            return true;
        }
        return false;
    }

    /** Each owner's deck, read once every library is laid out: the cards a
     *  seat that knows its list has identified from the start. */
    private void readDecks() {
        if (deckRead) {
            return;
        }
        for (int o = 0; o < n; o++) {
            if (libMirror.get(o).isEmpty()) {
                return;
            }
        }
        deckRead = true;
        for (K k : cards.values()) {
            Card c = k.card;
            if (c == null || c.isToken() || c.getPaperCard() == null || c.isImmutable() || k.owner < 0
                    || (k.zone != ZoneType.Library && k.zone != ZoneType.Hand && k.zone != ZoneType.Command)) {
                continue;
            }
            k.deck = true;
            deck.get(k.owner).merge(k.name, 1, Integer::sum);
            deckSize[k.owner]++;
        }
    }

    // ------------------------------------------------------------------
    // what the engine shows

    void shuffled(int owner) {
        Item it = new Item();
        it.shuffled = owner;
        queue.add(it);
    }

    /** The engine shows cards to a seat: a reveal, a look, the cards of a
     *  search or of a scry. `place`: the seat also learns where they are (the
     *  top cards of a library in their order). */
    void show(int viewer, Iterable<Card> shown, boolean place) {
        Item it = new Item();
        it.viewer = viewer;
        it.place = place;
        it.shown = new ArrayList<>();
        for (Card c : shown) {
            K k = c == null ? null : cards.get(c.getId());
            if (k != null) {
                it.shown.add(k);
            }
        }
        queue.add(it);
    }

    void event(V2Frame.PendingEvent ev) {
        Item it = new Item();
        it.ev = ev;
        queue.add(it);
    }

    // ------------------------------------------------------------------
    // resolve: bring every seat's knowledge up to now, writing the events on the way

    void resolve() {
        readDecks();
        // The engine posts a zone's own events (Removed, Added) before the move is one the tracker can
        // read. They are written once the move has been taken, so that their card is named to the seats
        // the move's own event names it to and to no other.
        List<Item> zoneEvents = new ArrayList<>();
        beforeMixing();
        findMany();
        List<Out> outs = new ArrayList<>();
        Map<Integer, Item> moving = new HashMap<>();
        Set<Integer> leaving = new HashSet<>();
        for (int qi = 0; qi < queue.size(); qi++) {
            Item it = queue.get(qi);
            if (it.ev != null) {
                if ("Zone".equals(it.ev.kind)) {
                    zoneEvents.add(it);
                    continue;
                }
                for (Item z : zoneEvents) {
                    outs.add(out(z.ev, moving, leaving));
                }
                zoneEvents.clear();
                arrived.clear();
                Out o = out(it.ev, moving, leaving);
                outs.add(o);
                if (o.moved != null) {
                    moving.remove(o.moved.k.id);
                }
            } else if (it.shuffled >= 0) {
                if (put != null) {          // what lay where has gone, and the effect may begin anew
                    final Put next = new Put();
                    next.by = put.by;
                    next.shut = put.shut;
                    put.of.stream().filter(o -> o.toOwner != it.shuffled).forEach(next.of::add);
                    put = next;
                }
                for (K k : cards.values()) {
                    if (k.rzone == ZoneType.Library && k.rzowner == it.shuffled) {
                        k.pastMove = false;
                        for (int s = 0; s < n; s++) {
                            if (lose(k, s)) {
                                counts.lostShuffle++;
                            }
                        }
                    }
                }
            } else if (it.shown != null) {
                shown(it);
            } else if (it.window != null) {
                for (int s = 0; s < n; s++) {
                    if (s == it.placer) {
                        know(it.placed, s);     // it chose the card, and the effect says where it went
                        continue;               // the others kept their order
                    }
                    if (s == it.arranger && !it.random) {
                        continue;       // it chose the places
                    }
                    for (K k : it.window) {
                        if (k != null && lose(k, s)) {
                            counts.lostArranged++;
                        }
                    }
                }
            } else {
                // how the card lies where it went: as its next move found it, or as it lies now
                boolean fdThere = it.k.fd;
                for (int qj = qi + 1; qj < queue.size(); qj++) {
                    if (queue.get(qj).k == it.k) {
                        fdThere = queue.get(qj).fromFd;
                        break;
                    }
                }
                moving.remove(it.k.id);
                leaving.remove(it.k.id);
                if (it.fromZone == ZoneType.Library) {
                    leaving.add(it.k.id);
                }
                if (it.many || it.shut) {
                    moving.put(it.k.id, it);
                }
                moved(it, fdThere, it.k.ctrl);
            }
        }
        for (Item z : zoneEvents) {
            outs.add(out(z.ev, moving, leaving));
        }
        settle(outs);
        arrived.clear();
        queue.clear();
        if (byNow == null) {        // the ability is done; the same one can resolve again
            put = null;
            orders = null;
        }
        poll();
        count();
    }

    private static boolean names(V2Frame.PendingEvent ev, Set<Integer> ids) {
        for (Object f : ev.f) {
            if (f instanceof Ref && ids.contains(((Ref) f).id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Cards shuffled face down enter one after another, and what the engine posts of one of them alone as its turn
     * comes would tell which that is: Jeskai Infiltrator is exiled face up, and is turned face down just before it
     * enters. Such an event is written before the first of them moves.
     */
    private void beforeMixing() {
        int first = -1, last = -1;
        final Map<Integer, Integer> enters = new HashMap<>();
        for (int i = 0; i < queue.size(); i++) {
            final Item it = queue.get(i);
            if (it.k != null && it.mixed && it.toZone == ZoneType.Battlefield) {
                first = first < 0 ? i : first;
                last = i;
                enters.put(it.k.id, i);
            }
        }
        if (enters.size() < 2) {
            return;
        }
        while (first > 0 && (queue.get(first - 1).ev != null && "Zone".equals(queue.get(first - 1).ev.kind)
                && names(queue.get(first - 1).ev, enters.keySet())
                || queue.get(first - 1).k != null && enters.containsKey(queue.get(first - 1).k.id))) {
            first--;        // the card has left the zone it was in
        }
        final List<Item> early = new ArrayList<>(), rest = new ArrayList<>();
        for (int i = first; i <= last; i++) {
            final Item it = queue.get(i);
            boolean of = false;
            if (it.ev != null && "CardStatsChanged".equals(it.ev.kind)) {
                for (Object f : it.ev.f) {
                    of |= f instanceof Ref && enters.getOrDefault(((Ref) f).id, -1) > i;
                }
            }
            (of ? early : rest).add(it);
        }
        if (early.isEmpty()) {
            return;
        }
        early.addAll(rest);
        for (int i = 0; i < early.size(); i++) {
            queue.set(first + i, early.get(i));
        }
    }

    /** Whether the item puts a card into a library from another zone. */
    private static boolean put(Item it) {
        return it.k != null && it.toZone == ZoneType.Library && it.came != null && it.came != ZoneType.Library;
    }

    /** Finds the zone each moved card came from, the one it last stood in where it stood in none for a moment, and
     *  marks the moves of effects that put two or more cards into libraries, one of them a card all could see. */
    private void findMany() {
        final Map<K, ZoneType> gone = new HashMap<>();
        final List<Item> puts = new ArrayList<>();
        for (Item it : queue) {
            if (it.k == null) {
                continue;
            }
            it.came = it.fromZone != null ? it.fromZone : gone.containsKey(it.k) ? gone.get(it.k) : it.k.goneFrom;
            gone.put(it.k, it.toZone == null && pub(it.came) ? it.came : null);
            if (put(it)) {
                puts.add(it);
            }
        }
        shut(puts);
        for (Item it : puts) {
            for (Item o : puts) {
                it.many |= o != it && o.by == it.by && (pub(it.came) || pub(o.came));
            }
        }
        if (puts.size() < 3) {
            return;
        }
        for (Item it : puts) {          // two cards of a hand and one all could see are one effect's too
            for (Item o : puts) {
                it.many |= o.by == it.by && o.many;
            }
        }
    }

    /**
     * An ask can come between two moves of one effect (Aetherspouts asks for each creature, and a commander's owner
     * whether it goes to the command zone instead). What went before it and what went after it are then told apart
     * by the ask, and that is a part of the order. Where the order is random or one a seat chose, the effect's moves
     * are told from there on to that seat alone; the others see at their next ask that the cards are gone.
     */
    private void shut(List<Item> puts) {
        final String now = puts.isEmpty() || byNow == null ? null : effect();
        for (Item it : puts) {
            it.shut = pub(it.came) && (it.random || it.orderer >= 0)
                    && (put != null && put.shut && put.by == it.by || now != null && it.by == byNow && now.equals(it.effect));
        }
    }

    /** The outermost effect of the engine that is at work on this thread; null: none. An ability's parts are worked
     *  one after the other and not one within the other, so that it is another once the part that moved is done. */
    private static String effect() {
        return StackWalker.getInstance().walk(f -> f.map(StackWalker.StackFrame::getClassName)
                .filter(c -> c.startsWith("forge.game.ability.effects.")).reduce((a, b) -> b).orElse(null));
    }

    /** What the engine posts of the cards that stay as others go, one after another: the characteristics, the
     *  attachments and the controllers that end with them. */
    private static final Set<String> ASIDE = Set.of("CardStatsChanged", "CardAttachment", "ControllerChanged");

    private Out out(V2Frame.PendingEvent ev, Map<Integer, Item> moving, Set<Integer> leaving) {
        Out o = new Out();
        o.ev = ev;
        if ("SpellResolved".equals(ev.kind) || "SpellRemovedFromStack".equals(ev.kind)) {
            // the ability's own card is among those it shuffled and put down: which it is now is not told
            ev.f.replaceAll(f -> f instanceof Ref && cards.containsKey(((Ref) f).id) && cards.get(((Ref) f).id).mixedIn
                    ? "{\"e\":" + ((Ref) f).id + ",\"see\":[]}" : f);
        }
        o.text = V2Frame.fields(ev, this);
        o.cut = "Shuffle".equals(ev.kind);
        if (ASIDE.contains(ev.kind)) {
            o.about = new java.util.TreeMap<>();
            for (Object f : ev.f) {
                if (f instanceof Ref) {
                    final StringBuilder sb = new StringBuilder();
                    ((Ref) f).write(sb, this);
                    o.about.put(((Ref) f).id, sb.toString());
                } else if (f instanceof Integer) {
                    o.about.put((Integer) f, "");
                }
            }
        }
        if ("Zone".equals(ev.kind) || "CardChangeZone".equals(ev.kind)) {
            for (Object f : ev.f) {
                o.cut |= f instanceof Ref && leaving.contains(((Ref) f).id);
                if (f instanceof Ref && moving.containsKey(((Ref) f).id)) {
                    o.moved = moving.get(((Ref) f).id);
                    break;
                }
            }
        }
        return o;
    }

    /**
     * Writes the events. The engine moves cards one after another, and where one effect puts several into a library
     * that order is the order they lie in: a random one, or one a seat chose and need not show (rule 401.4). Which
     * cards went there was seen by all, so their moves are written, in an order that says nothing of the library: by
     * the name every seat knows, a card not every seat knows after those, and cards alike in this by how long each
     * had been where it was, which was public too. What else the engine posted between them follows them, and then
     * what it posted of the cards that stay ({@link #aside}). A shuffle and a card that leaves a library stand where
     * they were: the moves before one and those after it are not mixed.
     */
    private void settle(List<Out> outs) {
        int at = 0;
        while (at < outs.size()) {
            int from = at;
            while (from < outs.size() && outs.get(from).moved == null && outs.get(from).about != null) {
                from++;             // posted as the first of the cards went
            }
            final Item first = from < outs.size() ? outs.get(from).moved : null;
            if (first == null) {
                V2Frame.writeEvent(outs.get(at).ev, outs.get(at).text);
                at++;
                continue;
            }
            int to = from;
            int cut = -1;
            boolean shut = false;
            final Map<Integer, Integer> gone = new HashMap<>();
            int seats = 0;
            for (int i = from; i < outs.size(); i++) {
                final Item it = outs.get(i).moved;
                cut = cut < 0 && outs.get(i).cut ? i : cut;
                if (it != null && it.by == first.by) {
                    if (cut >= 0) {
                        V2Frame.count(g, "order_cut");
                        break;
                    }
                    to = i;
                    gone.put(it.k.id, i);
                    if (it.shut) {
                        shut = true;
                        seats |= it.orderer < 0 ? 0 : 1 << it.orderer;
                    }
                }
            }
            final boolean several = shut || gone.size() > 1;
            while (several && to + 1 < outs.size() && outs.get(to + 1).about != null) {
                to++;               // and as the last of them did
            }
            final List<Out> moves = new ArrayList<>(), others = new ArrayList<>(), aside = new ArrayList<>();
            for (Out o : outs.subList(at, to + 1)) {
                (o.moved != null ? moves : several && o.about != null ? aside : others).add(o);
            }
            moves.sort((a, b) -> order(a.moved, b.moved));     // stable: a card's own events keep their order
            moves.addAll(others);
            for (Out o : moves) {
                V2Frame.writeEvent(o.ev, o.text);
            }
            if (!aside.isEmpty()) {
                V2Frame.count(g, "order_aside");
            }
            aside(aside, gone.keySet(), shut ? seats : -1);
            at = to + 1;
        }
    }

    /**
     * What the engine posted of other cards as those of `gone` went one after another. Where in the row it stands,
     * and which of `gone` it still names, tells how far the effect had come, and so the order. So it follows the
     * moves: the cards whose characteristics changed as one event, without those that went, and the rest by what it
     * says, without an event of the cards that went alone. `seats`: those the moves are told to (-1: all); the
     * others are not told of these either, and see at their next ask how the cards stand.
     */
    private static void aside(List<Out> outs, Set<Integer> gone, int seats) {
        final Map<Integer, String> stats = new java.util.TreeMap<>();
        Out last = null;
        boolean transform = false;
        final List<Out> rest = new ArrayList<>();
        for (Out o : outs) {
            if (gone.containsAll(o.about.keySet())) {
                continue;
            }
            if (!"CardStatsChanged".equals(o.ev.kind)) {
                rest.add(o);
                continue;
            }
            last = o;
            transform |= o.text.contains("\"transform\":true");
            o.about.forEach((id, text) -> {
                if (!gone.contains(id)) {
                    stats.put(id, text);
                }
            });
        }
        rest.sort(java.util.Comparator.comparing((Out o) -> o.ev.kind).thenComparing(o -> o.text));
        if (last != null) {
            last.text = "{\"cards\":[" + String.join(",", stats.values()) + "],\"transform\":" + transform + "}";
            rest.add(last);
        }
        for (Out o : rest) {
            if (seats >= 0) {
                o.ev.see = seats;
            }
            V2Frame.writeEvent(o.ev, o.text);
        }
    }

    /** By what was known of each as it left ({@link Item#past}), and not by what has become of it since: a card that
     *  was drawn again at once is not told apart from the others by its move. */
    private int order(Item a, Item b) {
        final Past x = a.past, y = b.past;
        final boolean px = x != null && (x.tracked & x.knows) == all;
        final boolean py = y != null && (y.tracked & y.knows) == all;
        if (px != py) {
            return px ? -1 : 1;
        }
        int c = px ? x.name.compareTo(y.name) : 0;
        if (c == 0 && (x == null) != (y == null)) {
            return x != null ? -1 : 1;
        }
        if (c == 0 && x != null) {
            c = Long.compare(x.left, y.left);
        }
        return c != 0 ? c : Integer.compare(a.k.id, b.k.id);
    }

    /** Whether two cards one effect put into a library may lie beside each other, so that which is which is a matter of
     *  their order: at one end, or either of them at both or at none. */
    private static boolean beside(Item a, Item b) {
        return !a.token && !b.token && a.by == b.by && a.toOwner == b.toOwner
                && (a.inClass == b.inClass || a.either || b.either || a.inClass == MIDDLE || b.inClass == MIDDLE);
    }

    /** Whether the resolving effect has put more than this card at this place of this library since it was last
     *  shuffled. The places are then in an order that only the seat that chose it knows, and a seat that took an
     *  earlier one to be placed loses it. */
    private boolean oneOfSeveral(Item it) {
        boolean several = it.shut;
        final int at = queue.indexOf(it);
        for (int step = -1; step < 2; step += 2) {
            for (int i = at + step; i >= 0 && i < queue.size() && queue.get(i).shuffled != it.toOwner; i += step) {
                several |= put(queue.get(i)) && beside(queue.get(i), it);
            }
        }
        if (it.by == null) {
            return several;
        }
        final Put next = new Put();
        next.by = it.by;
        next.shut = it.shut;
        if (put != null && put.by == it.by) {
            next.of.addAll(put.of);
            next.shut |= put.shut;
        }
        for (Item o : next.of) {
            if (o.k == it.k || !beside(o, it)) {
                continue;
            }
            several = true;
            for (int s = 0; o.k.rzone == ZoneType.Library && s < n; s++) {
                if (s != o.orderer && lose(o.k, s)) {
                    counts.lostArranged++;
                }
            }
        }
        if (several && !it.shut && it.either) {
            V2Frame.count(g, "order_empty_library");
        }
        next.of.removeIf(o -> o.k == it.k);
        next.of.add(it);
        put = next;
        return several;
    }

    private static void know(K k, int s) {
        k.tracked |= 1 << s;
        k.knows |= 1 << s;
    }

    private boolean lose(K k, int s) {
        if ((k.tracked & (1 << s)) == 0) {
            return false;
        }
        k.tracked &= ~(1 << s);
        k.knows &= ~(1 << s);
        k.sg[s]++;
        return true;
    }

    private int loseZone(ZoneType z, int zowner, int s, K except) {
        int lost = 0;
        for (K k : cards.values()) {
            if (k != except && k.rzone == z && k.rzowner == zowner && lose(k, s)) {
                lost++;
            }
        }
        return lost;
    }

    private static boolean pub(ZoneType z) {
        return z != null && z != ZoneType.Hand && z != ZoneType.Library;
    }

    private boolean mayLook(K k, int s) {
        try {
            return k.card != null && k.card.mayPlayerLook(seats.get(s));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Whether a seat knows the face of a face-down card in a public zone:
     *  the engine's own rule (CardView.canFaceDownBeShownTo). */
    private boolean faceKnown(K k, ZoneType z, int ctrl, int s) {
        return mayLook(k, s) || ((z == ZoneType.Battlefield || z == ZoneType.Stack) && ctrl == s);
    }

    private void moved(Item it, boolean fdThere, int ctrlThere) {
        K k = it.k;
        if (it.toName != null) {
            arrived.put(k.id, it.toName);
        }
        if (it.fromZone == null && k.away) {
            for (int s = 0; s < n; s++) {
                lose(k, s);         // the monarch's effect: gone, and put in the command zone again later
            }
            k.goneFrom = null;
        }
        k.away = false;
        // a card that stood in no zone for a moment comes from the public zone it left
        ZoneType a = it.fromZone == null ? k.goneFrom : it.fromZone, b = it.toZone;
        k.goneFrom = b == null && pub(a) ? a : null;
        final boolean several = pub(a) && b == ZoneType.Library && oneOfSeveral(it);
        k.pastBatch = it.many || it.shut;
        k.mixedIn = it.mixed && fdThere && b == ZoneType.Battlefield;
        k.pastSeats = !it.shut ? -1 : it.orderer < 0 ? 0 : 1 << it.orderer;
        if (pub(a) && b == ZoneType.Library) {
            Past p = new Past();
            p.name = it.fromName;
            p.tracked = k.tracked;
            p.knows = k.knows;
            p.sg = k.sg.clone();
            p.left = it.fromStamp;
            p.put = it.toStamp;
            k.past = p;
            it.past = p;
            k.pastMove = true;
        } else {
            k.pastMove = false;
        }
        for (int s = 0; s < n; s++) {
            int bit = 1 << s;
            boolean t = (k.tracked & bit) != 0;
            boolean kn = (k.knows & bit) != 0;
            boolean face = !fdThere || (pub(b) && faceKnown(k, b, ctrlThere, s));
            // what the move does to the seat's other cards in the place it left
            if (a == ZoneType.Hand && s != it.fromOwner) {
                if (!(pub(b) && !fdThere)) {
                    counts.lostHand += loseZone(ZoneType.Hand, it.fromOwner, s, k);    // any of them may be the one that left
                } else if (!t) {
                    for (K other : cards.values()) {                             // a copy it knew may be this one
                        if (other != k && other.rzone == ZoneType.Hand && other.rzowner == it.fromOwner
                                && other.name.equals(k.name) && lose(other, s)) {
                            counts.lostHand++;
                        }
                    }
                }
            }
            if (a == ZoneType.Library && it.outClass == MIDDLE && !t) {
                counts.lostLibrary += loseZone(ZoneType.Library, it.fromOwner, s, k);  // it cannot tell which place emptied
            }
            if (b == ZoneType.Library && it.inClass == MIDDLE) {
                counts.lostLibrary += loseZone(ZoneType.Library, it.toOwner, s, k);
            }
            // what it does to the card itself
            if (b == null) {
                if (!pub(a)) {
                    lose(k, s);
                }   // else a token that ceased to exist: the seat saw which one it was
            } else if (pub(b)) {
                // cards shuffled face down before they enter keep no link to what they were (point 4)
                boolean link = t && (pub(a) || face) && !(it.mixed && fdThere);
                if (it.mixed && fdThere && t) {
                    counts.lostMixed++;
                }
                if (t && !link) {
                    lose(k, s);
                }
                k.tracked |= bit;
                if (face || (link && kn)) {
                    k.knows |= bit;
                } else {
                    k.knows &= ~bit;
                }
            } else if (b == ZoneType.Hand) {
                boolean keeps = s == it.toOwner || (t && kn && (pub(a) || a == ZoneType.Library));
                if (keeps) {
                    k.tracked |= bit;
                    k.knows |= bit;
                } else {
                    lose(k, s);
                }
            } else {    // into a library
                boolean chose = a == ZoneType.Hand ? s == it.fromOwner
                        : a == ZoneType.Library ? s == it.arranger : !several || s == it.orderer;
                boolean keeps = t && kn && chose && !it.random && it.inClass != MIDDLE;
                if (s == it.placer) {
                    know(k, s);
                } else if (!keeps) {
                    lose(k, s);
                }
            }
        }
        k.rzone = b;
        k.rzowner = it.toOwner;
    }

    private void shown(Item it) {
        int s = it.viewer;
        int bit = 1 << s;
        // every card shown is identified, with what the seat has placed already
        Map<Integer, Map<String, Integer>> byOwner = new HashMap<>();
        Set<K> counted = new HashSet<>(it.shown);
        for (K k : cards.values()) {
            if ((k.knows & bit) != 0 && k.rzone != null) {
                counted.add(k);
            }
        }
        for (K k : counted) {
            if (k.deck && k.owner >= 0) {
                byOwner.computeIfAbsent(k.owner, x -> new HashMap<>()).merge(k.name, 1, Integer::sum);
            }
        }
        for (Map.Entry<Integer, Map<String, Integer>> e : byOwner.entrySet()) {
            Map<String, Integer> m = most.get(s).get(e.getKey());
            for (Map.Entry<String, Integer> c : e.getValue().entrySet()) {
                m.merge(c.getKey(), c.getValue(), Math::max);
            }
        }
        for (K k : it.shown) {
            if (k.rzone == null) {
                continue;
            }
            if (pub(k.rzone) || k.rzone == ZoneType.Hand || (it.place && k.rzone == ZoneType.Library)) {
                k.tracked |= bit;
                k.knows |= bit;
            } else if ((k.tracked & bit) == 0) {
                // shown and not followed: the showing names it to the seat, as a card it has not met
                k.sg[s]++;
            }
        }
    }

    /** A card in a showing: named to the seats it is shown to, whether or not they can follow it after. */
    void refShown(StringBuilder sb, int id, int viewers) {
        K k = cards.get(id);
        sb.append("{\"e\":").append(id);
        if (k == null) {
            sb.append(",\"see\":[]");
        } else {
            int see = (k.tracked & k.knows) | viewers;
            sb.append(",\"n\":").append(Obs.q(k.now));
            if (see != all) {
                seatsField(sb, "see", see);
            }
            sg(sb, k);
        }
        sb.append('}');
    }

    /** What stands open to a seat without any move: its own hand, a public
     *  card, and whatever the engine lets it look at. */
    private void poll() {
        if (V2Frame.SKIP.contains("know")) {
            return;
        }
        for (K k : cards.values()) {
            if (k.zone == null) {
                continue;
            }
            k.rzone = k.zone;
            k.rzowner = k.zowner;
            int looked = 0;
            for (int s = 0; s < n; s++) {
                int bit = 1 << s;
                if (pub(k.zone)) {
                    k.tracked |= bit;
                    if (!k.fd || faceKnown(k, k.zone, k.ctrl, s)) {
                        k.knows |= bit;
                    }
                } else if (k.zone == ZoneType.Hand && s == k.zowner) {
                    k.tracked |= bit;
                    k.knows |= bit;
                } else if (mayLook(k, s)) {
                    if ((k.tracked & k.knows & bit) == 0) {
                        looked |= bit;
                    }
                    k.tracked |= bit;
                    k.knows |= bit;
                }
            }
            if (looked != 0) {
                V2Frame.mayLook(k.id, looked);
            }
        }
    }

    /** Whether a seat knows a card and can point at it. */
    boolean has(int seat, int id) {
        K k = cards.get(id);
        return k != null && (k.tracked & k.knows & (1 << seat)) != 0;
    }

    private void count() {
        for (int s = 0; s < n; s++) {
            for (int o = 0; o < n; o++) {
                Map<String, Integer> m = most.get(s).get(o);
                for (Map.Entry<String, Integer> e : placed(s, o).entrySet()) {
                    m.merge(e.getKey(), e.getValue(), Math::max);
                }
            }
        }
    }

    private Map<String, Integer> placed(int s, int o) {
        Map<String, Integer> out = new HashMap<>();
        for (K k : cards.values()) {
            if (k.deck && k.owner == o && k.zone != null && (k.knows & (1 << s)) != 0) {
                out.merge(k.name, 1, Integer::sum);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // what the frame writes

    /** A card reference: {"e":id}, with the name when every seat that can
     *  point at the card knows it, `see` when not every seat can point at it,
     *  and sg when not zero. `more` is appended inside the braces. */
    void ref(StringBuilder sb, int id, String more) {
        ref(sb, id, null, more);
    }

    /** The same with the name the card showed when it was referred to; null: the one it shows now. */
    void ref(StringBuilder sb, int id, String name, String more) {
        K k = cards.get(id);
        sb.append("{\"e\":").append(id);
        if (k == null) {
            sb.append(",\"see\":[]");
        } else {
            if (k.tracked != 0 && k.knows == k.tracked) {
                sb.append(",\"n\":").append(Obs.q(name == null ? k.now : name));
            }
            if (k.tracked != all) {
                seatsField(sb, "see", k.tracked);
            }
            sg(sb, k);
        }
        if (more != null) {
            sb.append(more);
        }
        sb.append('}');
    }

    /** A reference in the event of a move, or to an object a trigger was caused by. Where the object was public and
     *  has since been put into a library, it is written as it was known when it left ({@link Past}): `stamp` is the
     *  object's, or -1 for the move's own event. */
    void refPast(StringBuilder sb, int id, long stamp, String name, String more) {
        K k = cards.get(id);
        Past p = k == null ? null : k.past;
        boolean that = p != null && (stamp < 0 ? k.pastMove : stamp == p.left || stamp == p.put);
        if (!that || !(k.pastBatch && stamp < 0) && (p.tracked & ~k.tracked) == 0 && (p.knows & ~k.knows) == 0) {
            ref(sb, id, name, more);
            return;
        }
        sb.append("{\"e\":").append(id);
        if (p.tracked != 0 && p.knows == p.tracked) {
            sb.append(",\"n\":").append(Obs.q(p.name));
        }
        final int seats = p.tracked & (stamp < 0 ? k.pastSeats : -1);
        if (seats != all) {
            seatsField(sb, "see", seats);
        }
        sb.append(",\"sg\":").append(java.util.Arrays.toString(p.sg).replace(" ", ""));
        if (more != null) {
            sb.append(more);
        }
        sb.append('}');
    }

    /** The frame shows the game as it stands: a card that is in no zone now is seen to be gone. */
    void observed() {
        for (K k : cards.values()) {
            if (k.zone == null && k.goneFrom != null) {
                k.away = true;
            }
        }
    }

    /** Whether the card stands in a zone the frame shows. */
    boolean stands(int id) {
        K k = cards.get(id);
        return k != null && k.zone != null;
    }

    /** The name the card of a held zone event had when it arrived; null: no move of it was seen. */
    String arrived(int id) {
        return arrived.get(id);
    }

    /** The name a card shows as the game stands; null for one the tracker has not met. */
    String now(int id) {
        K k = cards.get(id);
        return k == null ? null : k.now;
    }

    void sg(StringBuilder sb, K k) {
        boolean any = false;
        for (int x : k.sg) {
            any |= x != 0;
        }
        if (any) {
            sb.append(",\"sg\":[");
            for (int s = 0; s < n; s++) {
                sb.append(s > 0 ? "," : "").append(k.sg[s]);
            }
            sb.append(']');
        }
    }

    static void seatsField(StringBuilder sb, String key, int mask) {
        sb.append(",\"").append(key).append("\":[");
        boolean first = true;
        for (int s = 0; s < 31; s++) {
            if ((mask & (1 << s)) != 0) {
                sb.append(first ? "" : ",").append(s);
                first = false;
            }
        }
        sb.append(']');
    }

    /** The library cards some seat can place, for the observation. */
    List<K> knownLibrary() {
        List<K> out = new ArrayList<>();
        for (K k : cards.values()) {
            if (k.zone == ZoneType.Library && k.knows != 0 && k.card != null) {
                out.add(k);
            }
        }
        out.sort((a, b) -> a.id - b.id);
        return out;
    }

    /** The observation's `rest`: for a seat and an owner, the names of the
     *  owner's cards the seat has identified and cannot now place. */
    void rest(StringBuilder sb, boolean[] knowsList) {
        sb.append(",\"rest\":[");
        boolean first = true;
        for (int s = 0; s < n; s++) {
            for (int o = 0; o < n; o++) {
                boolean own = s == o && knowsList[s] && deckRead;
                Map<String, Integer> ident = own ? deck.get(o) : most.get(s).get(o);
                Map<String, Integer> placed = placed(s, o);
                int identified = 0;
                List<String> flat = new ArrayList<>();
                for (Map.Entry<String, Integer> e : ident.entrySet()) {
                    identified += e.getValue();
                    for (int i = e.getValue() - placed.getOrDefault(e.getKey(), 0); i > 0; i--) {
                        flat.add(e.getKey());
                    }
                }
                boolean whole = own || (deckRead && deckSize[o] > 0 && identified >= deckSize[o]);
                if (flat.isEmpty() && !whole) {
                    continue;
                }
                // the reader holds the list to code-point order
                flat.sort((x, y) -> {
                    int i = 0;
                    int j = 0;
                    while (i < x.length() && j < y.length()) {
                        int cx = x.codePointAt(i);
                        int cy = y.codePointAt(j);
                        if (cx != cy) {
                            return Integer.compare(cx, cy);
                        }
                        i += Character.charCount(cx);
                        j += Character.charCount(cy);
                    }
                    return Integer.compare(x.length() - i, y.length() - j);
                });
                sb.append(first ? "" : ",").append("{\"s\":").append(s).append(",\"o\":").append(o).append(",\"n\":[");
                first = false;
                for (int i = 0; i < flat.size(); i++) {
                    sb.append(i > 0 ? "," : "").append(Obs.q(flat.get(i)));
                }
                sb.append(']');
                if (whole) {
                    sb.append(",\"whole\":true");
                }
                sb.append('}');
            }
        }
        sb.append(']');
    }

    Map<String, Integer> counters() {
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("know_moves", counts.moves);
        out.put("know_lost_shuffle", counts.lostShuffle);
        out.put("know_lost_hand", counts.lostHand);
        out.put("know_lost_library", counts.lostLibrary);
        out.put("know_lost_arranged", counts.lostArranged);
        out.put("know_lost_mixed", counts.lostMixed);
        out.put("know_limbo", counts.limbo);
        return out;
    }
}
