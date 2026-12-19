package forge.ai.anvil;

import java.io.ByteArrayOutputStream;
import java.util.List;

import forge.game.Game;
import forge.game.player.Player;

/**
 * A worker's session with v2's server (Anvil's anvil/v2/contract/wire.proto), without its transport. The wire
 * carries the frame's records byte for byte: the session is handed each record as the frame writes it
 * ({@link V2Frame.Tap}), and an ask sends every record since the worker's last message for the game, the last of
 * them the ask's own. The game has a cursor, the count of its records sent; the server answers with the count it
 * holds, and a gap or a repeat is never patched.
 *
 * Three things can come of an ask (the ruling of 12-19 in Anvil's running record):
 *   an answer, which is checked against the ask before it is taken;
 *   a fault, of the contract's closed list, for which the seat's controller applies the stock answer once;
 *   a loss (a deadline's expiry, a stream that ended, another ask's answer, a count of records the server
 *   says it holds that is not the count sent), which voids the game. A loss ends the session, and the worker opens another before its next game.
 * A session holds one game at a time, and every seat of the game that the model plays answers through it.
 *
 * At interface version 5 the server's hello names the network it serves, and a game's record names a seat's
 * generating network from it ({@link #network()}); and a game's close has a reply, the count of the game's records
 * the server holds. A close comes to one of four things, each counted, and none of them voids the game (the
 * user's ruling, 12-19: every answer of the game was the server's and the frame the worker wrote is whole):
 *   confirmed, the server holds the worker's own count;
 *   another count, the server holds more or fewer (a game it read no further after the fault `record`);
 *   no reply inside the deadline an answer has;
 *   the session lost, the close not sent or the stream ended before its reply.
 * After the last two the stream is dropped, so that a late reply is never read on the next game.
 */
public final class V2Wire implements V2Frame.Tap {
    /** The wire itself: gRPC in forge-gui-desktop, a stand-in in the tests. Every call blocks. */
    public interface Transport {
        /** Opens a session, the hello both ways. Returns null, or why there is none. */
        String connect(int interfaceVersion, int storeSchema, String catalogueSha256);

        /** GameOpen. Returns null, or why the session is lost. */
        String open(String gameId, byte[] gameRecord);

        /** An Ask and its Answer. `first` is the place of the first of `records` in the game's frame. */
        Reply ask(String gameId, long seq, byte[] records, long first);

        /** GameClose and its Closed, waited for as an answer is. */
        Closed close(String gameId, byte[] records, long first);

        /** The network the server's hello named: the served iteration's name, "" where it named none. */
        default String checkpoint() {
            return "";
        }

        /** The SHA-256 of that iteration's manifest; "" for a server that holds no network. */
        default String checkpointSha256() {
            return "";
        }

        /** Ends the session's stream, after a loss. */
        void drop();

        /** Whether the server has asked the worker to finish its game and leave. */
        boolean draining();

        /** Whether the session's stream still carries a message there and back. Asked between games. */
        boolean alive();
    }

    /** What came of an ask. Exactly one of `lost`, `fault`, `picks` and `number` is set. */
    public static final class Reply {
        public String lost;
        public String fault;
        public List<Integer> picks;
        public Long number;
        public double[] logp = new double[0];
        public double temp = 1.0;
        public boolean greedy;
        /** The count of the game's records the server holds after the ask. */
        public long held;

        public static Reply lost(String why) {
            Reply r = new Reply();
            r.lost = why;
            return r;
        }
    }

    /** What came of a close. `lost`: why the session is lost (the close was not sent, the stream ended, another
     *  message came in the reply's place). `late`: no reply inside the deadline. Else `held` is the count of the
     *  game's records the server holds once it has taken the close. */
    public static final class Closed {
        public String lost;
        public boolean late;
        public long held;

        public static Closed lost(String why) {
            Closed c = new Closed();
            c.lost = why;
            return c;
        }

        public static Closed late() {
            Closed c = new Closed();
            c.late = true;
            return c;
        }

        public static Closed held(long held) {
            Closed c = new Closed();
            c.held = held;
            return c;
        }
    }

    private final Transport transport;
    private final String name;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream(1 << 16);
    private int pendingRecords;
    private long sent;
    private String gameId;
    private boolean opened;
    /** The server reads the game no further (its fault `record`): no later ask of the game is sent. */
    private boolean dead;
    private String lost;
    private boolean session;
    private int lostGames;
    private int closesConfirmed;
    private int closesDiffer;
    private int closesLate;
    private int closesLost;
    /** The network the session's server serves, from its hello; null where the hello named none. */
    private volatile String network;

    /** `name`: what a game's record names as the generating network of a seat this session answers, where the
     *  server's hello names none. */
    public V2Wire(Transport transport, String name) {
        this.transport = transport;
        this.name = name;
    }

    /** Opens a session. Returns null, or why there is none. */
    public String connect() {
        String err = transport.connect(V2Frame.INTERFACE_VERSION, V2Frame.SCHEMA_VERSION, V2Frame.CATALOGUE_SHA256);
        session = err == null;
        if (session) {
            String ckpt = transport.checkpoint();
            String sha = transport.checkpointSha256();
            network = ckpt == null || ckpt.isEmpty() ? null : sha == null || sha.isEmpty() ? ckpt : ckpt + "@" + sha;
        }
        return err;
    }

    /**
     * What a game's record names as the generating network of a seat this session answers (the record's `ckpt`):
     * "<checkpoint>@<checkpoint_sha256>" from the hello of the session the game is played on, the checkpoint
     * alone where the server sent no hash (one that holds no network names itself), and the worker's own name
     * where the hello named nothing.
     */
    public String network() {
        return network != null ? network : name;
    }

    public boolean ready() {
        return session;
    }

    public boolean draining() {
        return transport.draining();
    }

    /** Why the game being played, or the one last played, is void; null when it is not. */
    public String lost() {
        return lost;
    }

    public int lostGames() {
        return lostGames;
    }

    /** The closes the server answered with the worker's own count of the game's records. */
    public int closesConfirmed() {
        return closesConfirmed;
    }

    /** The closes the server answered with another count: it holds more or fewer of the game's records than the
     *  worker wrote. Such a game stands. */
    public int closesDiffer() {
        return closesDiffer;
    }

    /** The closes that had no reply inside the deadline. Such a game stands. */
    public int closesLate() {
        return closesLate;
    }

    /** The closes whose session was lost: the close could not be sent, or the stream ended before its reply.
     *  Such a game stands: every answer of it was the server's, and the frame the worker wrote is whole. */
    public int closesLost() {
        return closesLost;
    }

    /** Between games: a session whose stream has ended while the worker was not asking is ended here, so that
     *  the next game is played on a new one and is not void for a loss that fell in no game. */
    public synchronized void check() {
        if (session && !transport.alive()) {
            session = false;
            transport.drop();
        }
    }

    private void lose(String why) {
        if (lost == null) {
            lost = why;
            lostGames++;
            System.err.println("[v2-wire] game " + gameId + " is void: " + why);
        }
        if (session) {
            session = false;
            transport.drop();
        }
    }

    // ------------------------------------------------------------------
    // the frame's records

    @Override
    public synchronized void start(String id) {
        gameId = id;
        pending.reset();
        pendingRecords = 0;
        sent = 0;
        opened = false;
        dead = false;
        lost = null;
        if (!session) {
            lose("no_session");
        }
    }

    @Override
    public synchronized void wrote(byte[] line) {
        if (gameId == null || lost != null) {
            return;
        }
        if (!opened) {
            opened = true;
            sent = 1;
            String err = transport.open(gameId, line);
            if (err != null) {
                lose(err);
            }
            return;
        }
        pending.write(line, 0, line.length);
        pendingRecords++;
    }

    @Override
    public synchronized void end() {
        if (gameId != null && opened && lost == null) {
            // the worker's own count of the game's records: what it has sent and what the close carries
            final long wrote = sent + pendingRecords;
            Closed c = transport.close(gameId, pending.toByteArray(), sent);
            if (c == null) {
                c = Closed.lost("no reply from the transport");
            }
            if (c.lost != null || c.late) {
                if (c.late) {
                    closesLate++;
                    System.err.println("[v2-wire] game " + gameId + ": its close had no reply in time; the game stands");
                } else {
                    closesLost++;
                    System.err.println("[v2-wire] game " + gameId + ": its close was lost with the session ("
                            + c.lost + "); the game stands");
                }
                // the stream is dropped, so that a reply that comes late is never read in another game
                if (session) {
                    session = false;
                    transport.drop();
                }
            } else if (c.held != wrote) {
                closesDiffer++;
                System.err.println("[v2-wire] game " + gameId + ": the server holds " + c.held
                        + " of its records and the worker wrote " + wrote + "; the game stands");
            } else {
                closesConfirmed++;
            }
        }
        gameId = null;
        pending.reset();
        pendingRecords = 0;
    }

    // ------------------------------------------------------------------
    // a seat's answers

    /** The answerer of one seat of the games this session plays. */
    public V2Answerer seat() {
        return new Seat();
    }

    private synchronized Reply put(V2Ask a, long s) {
        Reply r = new Reply();
        if (lost != null) {
            return Reply.lost(lost);
        }
        if (s < 0 || !opened || dead) {
            // the ask's record was not written, or the server reads the game no further: no ask is sent
            r.fault = "record";
            return r;
        }
        byte[] records = pending.toByteArray();
        long first = sent;
        sent += pendingRecords;
        pending.reset();
        pendingRecords = 0;
        r = transport.ask(gameId, s, records, first);
        if (r.lost != null) {
            lose(r.lost);
            return r;
        }
        if ("record".equals(r.fault)) {
            // The server reads the game no further, whatever it holds of it: a game it never opened, records
            // that do not continue the game where it holds it, a record it cannot read. It is the contract's
            // fault and no loss; a gap or a repeat is not patched, since nothing more of the game is sent.
            dead = true;
            return r;
        }
        if (r.held != sent) {
            lose("cursor");             // the server says it read on and holds another count than was sent
            return Reply.lost(lost);
        }
        if (r.fault == null && !a.takes(r.picks, r.number)) {
            Reply bad = new Reply();
            bad.fault = "invalid_reply";
            bad.held = r.held;
            return bad;
        }
        return r;
    }

    private final class Seat implements V2Answerer {
        private double[] logp = new double[0];
        private double temp = 1.0;
        private boolean greedy;
        private String fault;

        @Override
        public List<Integer> answer(Game g, Player p, V2Ask a, long s) {
            Reply r = put(a, s);
            fault = r.fault;
            if (r.lost != null || r.fault != null) {
                return null;
            }
            logp = r.logp;
            temp = r.temp;
            greedy = r.greedy;
            return a.form.equals("number") ? List.of((int) (long) r.number) : r.picks;
        }

        @Override
        public String fault() {
            return fault;
        }

        @Override
        public String lost() {
            return lost;
        }

        @Override
        public double[] logp() {
            return logp;
        }

        @Override
        public double temp() {
            return temp;
        }

        @Override
        public boolean greedy() {
            return greedy;
        }

        @Override
        public String by() {
            return "model";
        }

        /** The network the session's server named in its hello, read when the game's record is written. */
        @Override
        public String name() {
            return network();
        }

        /** The server draws each answer from the ask's own place, so an undone action leaves the seat no state
         *  to put back. */
        @Override
        public Object save() {
            return null;
        }

        @Override
        public void restore(Object saved) {
        }
    }
}
