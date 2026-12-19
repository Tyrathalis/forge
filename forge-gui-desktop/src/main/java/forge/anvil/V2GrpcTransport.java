package forge.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.google.protobuf.ByteString;

import forge.ai.anvil.V2Wire;
import forge.anvil.bridge.v2.Answer;
import forge.anvil.bridge.v2.Ask;
import forge.anvil.bridge.v2.Closed;
import forge.anvil.bridge.v2.GameClose;
import forge.anvil.bridge.v2.GameOpen;
import forge.anvil.bridge.v2.SeatBridgeGrpc;
import forge.anvil.bridge.v2.ServerHello;
import forge.anvil.bridge.v2.ServerMsg;
import forge.anvil.bridge.v2.WorkerHello;
import forge.anvil.bridge.v2.WorkerMsg;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

/**
 * The gRPC transport of v2's wire (src/main/proto/anvil_v2_wire.proto, kept identical to Anvil's
 * anvil/v2/contract/wire.proto): one long-lived stream a session, one outstanding ask at a time, since the game
 * thread blocks on its answer. The session's logic is forge.ai.anvil.V2Wire; this class moves its messages.
 *
 * An ask that is not answered inside its deadline, a stream that ends and an answer that is not the outstanding
 * ask's are each a loss: the game is void and the stream is dropped, so that no late answer is ever read as the
 * answer to a later ask (the old bridge's issue #9). The deadline is the server's default from its hello;
 * -Danvil.v2.deadline.ms sets another, and it is an operational knob and no part of a correctness argument.
 *
 * A game's close waits for its Closed as an ask waits for its answer, inside the same deadline. The hello's
 * `checkpoint` and `checkpoint_sha256` are kept for the session, and the game record's `ckpt` is written from
 * them (V2Wire.network).
 */
public final class V2GrpcTransport implements V2Wire.Transport {
    /** The stream ended: by the server, by the network, or by an abort that says why. */
    private static final class Ended {
        final String why;

        Ended(String why) {
            this.why = why;
        }
    }

    private final ManagedChannel channel;
    private final String workerId;
    private final String forkCommit;
    private final int deadlineOverride = Integer.getInteger("anvil.v2.deadline.ms", 0);
    private final int helloMs = Integer.getInteger("anvil.v2.hello.ms", 60000);
    private final int pingMs = Integer.getInteger("anvil.v2.ping.ms", 10000);
    private long nonce;
    private StreamObserver<WorkerMsg> out;
    private LinkedBlockingQueue<Object> in;
    private int deadlineMs;
    private String checkpoint = "";
    private String checkpointSha256 = "";
    /** Why the session's stream has ended, once it has been read to have. */
    private String ended;
    private volatile boolean draining;

    public V2GrpcTransport(String host, int port, String workerId, String forkCommit) {
        this.channel = ManagedChannelBuilder.forAddress(host, port).usePlaintext()
                .maxInboundMessageSize(64 << 20).build();
        this.workerId = workerId;
        this.forkCommit = forkCommit == null ? "" : forkCommit;
    }

    @Override
    public String connect(int interfaceVersion, int storeSchema, String catalogueSha256) {
        drop();
        final LinkedBlockingQueue<Object> q = new LinkedBlockingQueue<>();
        final StreamObserver<WorkerMsg> stream;
        try {
            stream = SeatBridgeGrpc.newStub(channel).session(new StreamObserver<ServerMsg>() {
                @Override
                public void onNext(ServerMsg msg) {
                    if (msg.hasDrain()) {
                        draining = true;
                    } else {
                        q.add(msg);
                    }
                }

                @Override
                public void onError(Throwable t) {
                    Status s = Status.fromThrowable(t);
                    q.add(new Ended(s.getCode() + (s.getDescription() == null ? "" : ": " + s.getDescription())));
                }

                @Override
                public void onCompleted() {
                    q.add(new Ended("the server closed the stream"));
                }
            });
            stream.onNext(WorkerMsg.newBuilder().setHello(WorkerHello.newBuilder()
                    .setInterfaceVersion(interfaceVersion).setStoreSchema(storeSchema).setWorkerId(workerId)
                    .setForkCommit(forkCommit).setCatalogueSha256(catalogueSha256)).build());
        } catch (RuntimeException e) {
            return "hello: " + e;
        }
        Object m = poll(q, helloMs);
        if (m instanceof ServerMsg && ((ServerMsg) m).hasHello()) {
            ServerHello h = ((ServerMsg) m).getHello();
            if (h.getInterfaceVersion() != interfaceVersion || !h.getCatalogueSha256().equals(catalogueSha256)) {
                cancel(stream);
                return "hello: the server is at interface " + h.getInterfaceVersion() + " and this worker at "
                        + interfaceVersion + ", or their catalogues differ";
            }
            deadlineMs = deadlineOverride > 0 ? deadlineOverride
                    : h.getDefaultDeadlineMs() > 0 ? h.getDefaultDeadlineMs() : 30000;
            checkpoint = h.getCheckpoint();
            checkpointSha256 = h.getCheckpointSha256();
            out = stream;
            in = q;
            ended = null;
            return null;
        }
        cancel(stream);
        return m == null ? "hello: no answer in " + helloMs + " ms"
                : m instanceof Ended ? "hello: " + ((Ended) m).why : "hello: another message came first";
    }

    private static Object poll(LinkedBlockingQueue<Object> q, long ms) {
        try {
            return q.poll(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Ended("interrupted");
        }
    }

    private static void cancel(StreamObserver<WorkerMsg> stream) {
        try {
            stream.onError(Status.CANCELLED.withDescription("the worker dropped the session").asRuntimeException());
        } catch (RuntimeException ignored) {
        }
    }

    private String send(WorkerMsg msg) {
        if (out == null) {
            return "no_session";
        }
        Object early = in.peek();
        if (early instanceof Ended) {
            ended = ((Ended) early).why;
        }
        if (ended != null) {
            return "stream: " + ended;
        }
        try {
            out.onNext(msg);
            return null;
        } catch (RuntimeException e) {
            return "send: " + e;
        }
    }

    @Override
    public String open(String gameId, byte[] gameRecord) {
        return send(WorkerMsg.newBuilder().setGameOpen(GameOpen.newBuilder().setGameId(gameId)
                .setGameRecord(ByteString.copyFrom(gameRecord))).build());
    }

    @Override
    public V2Wire.Reply ask(String gameId, long seq, byte[] records, long first) {
        String err = send(WorkerMsg.newBuilder().setAsk(Ask.newBuilder().setGameId(gameId).setSeq(seq)
                .setRecords(ByteString.copyFrom(records)).setDeadlineMs(deadlineOverride).setFirst(first)).build());
        if (err != null) {
            return V2Wire.Reply.lost(err);
        }
        final long until = System.nanoTime() + deadlineMs * 1000000L;
        while (true) {
            long left = (until - System.nanoTime()) / 1000000L;
            Object m = left <= 0 ? null : poll(in, left);
            if (m == null) {
                return V2Wire.Reply.lost("deadline: no answer to ask " + seq + " in " + deadlineMs + " ms");
            }
            if (m instanceof Ended) {
                ended = ((Ended) m).why;
                return V2Wire.Reply.lost("stream: " + ended);
            }
            ServerMsg msg = (ServerMsg) m;
            if (msg.hasPing()) {
                continue;               // a ping's answer that came after its own wait
            }
            if (!msg.hasAnswer()) {
                return V2Wire.Reply.lost("desync: a message that is no answer");
            }
            Answer a = msg.getAnswer();
            if (!a.getGameId().equals(gameId) || a.getSeq() != seq) {
                return V2Wire.Reply.lost("desync: an answer to " + a.getGameId() + "/" + a.getSeq()
                        + " where " + gameId + "/" + seq + " was asked");
            }
            return reply(a);
        }
    }

    private static V2Wire.Reply reply(Answer a) {
        V2Wire.Reply r = new V2Wire.Reply();
        r.held = a.getHeld();
        switch (a.getAnswerCase()) {
            case PICKS:
                List<Integer> picks = new ArrayList<>(a.getPicks().getIndicesCount());
                for (int i : a.getPicks().getIndicesList()) {
                    picks.add(i);
                }
                r.picks = picks;
                break;
            case NUMBER:
                r.number = a.getNumber();
                break;
            case FAULT:
                switch (a.getFault()) {
                    case SERVER_DECLINE: r.fault = "server_decline"; break;
                    case MODEL_ERROR: r.fault = "model_error"; break;
                    case UNFIT: r.fault = "unfit"; break;
                    case TRIVIAL_ASK: r.fault = "trivial_ask"; break;
                    case RECORD: r.fault = "record"; break;
                    case MEMORY: r.fault = "memory"; break;
                    default: r.fault = "invalid_reply"; break;      // no reason the contract's list holds
                }
                return r;
            default:
                r.fault = "invalid_reply";                          // neither picks, a number nor a fault
                return r;
        }
        if (a.hasSampling()) {
            r.logp = new double[a.getSampling().getLogpCount()];
            for (int i = 0; i < r.logp.length; i++) {
                r.logp[i] = a.getSampling().getLogp(i);
            }
            r.temp = a.getSampling().getTemperature();
            r.greedy = a.getSampling().getGreedy();
        }
        return r;
    }

    @Override
    public String checkpoint() {
        return checkpoint;
    }

    @Override
    public String checkpointSha256() {
        return checkpointSha256;
    }

    /** The close and its reply. No ask is outstanding when a game closes, so nothing else can be on the stream
     *  but an older ping's answer; anything else in the reply's place is a loss of the session, as it is for an
     *  ask. */
    @Override
    public V2Wire.Closed close(String gameId, byte[] records, long first) {
        String err = send(WorkerMsg.newBuilder().setGameClose(GameClose.newBuilder().setGameId(gameId)
                .setRecords(ByteString.copyFrom(records)).setFirst(first)).build());
        if (err != null) {
            return V2Wire.Closed.lost(err);
        }
        final long until = System.nanoTime() + deadlineMs * 1000000L;
        while (true) {
            long left = (until - System.nanoTime()) / 1000000L;
            Object m = left <= 0 ? null : poll(in, left);
            if (m == null) {
                return V2Wire.Closed.late();
            }
            if (m instanceof Ended) {
                ended = ((Ended) m).why;
                return V2Wire.Closed.lost("stream: " + ended);
            }
            ServerMsg msg = (ServerMsg) m;
            if (msg.hasPing()) {
                continue;               // a ping's answer that came after its own wait
            }
            if (!msg.hasClosed()) {
                return V2Wire.Closed.lost("desync: a message that is no reply to a close");
            }
            Closed c = msg.getClosed();
            if (!c.getGameId().equals(gameId)) {
                return V2Wire.Closed.lost("desync: the reply to the close of " + c.getGameId() + " where "
                        + gameId + " was closed");
            }
            return V2Wire.Closed.held(c.getHeld());
        }
    }

    @Override
    public void drop() {
        if (out != null) {
            cancel(out);
        }
        out = null;
        in = null;
    }

    @Override
    public boolean draining() {
        return draining;
    }

    /** A ping there and back: the server answers it in its place, behind the asks it holds. No game is open
     *  when this is asked, so nothing else can be on the stream but an older ping's answer. */
    @Override
    public boolean alive() {
        final long want = ++nonce;
        if (send(WorkerMsg.newBuilder().setPing(forge.anvil.bridge.v2.Ping.newBuilder().setNonce(want)).build())
                != null) {
            return false;
        }
        final long until = System.nanoTime() + pingMs * 1000000L;
        while (true) {
            long left = (until - System.nanoTime()) / 1000000L;
            Object m = left <= 0 ? null : poll(in, left);
            if (m == null) {
                return false;
            }
            if (m instanceof Ended) {
                ended = ((Ended) m).why;
                return false;
            }
            ServerMsg msg = (ServerMsg) m;
            if (!msg.hasPing()) {
                return false;
            }
            if (msg.getPing().getNonce() == want) {
                return true;
            }
        }
    }

    /** The worker is leaving: the stream is closed, and what was sent is given a moment to go. */
    public void shutdown() {
        if (out != null) {
            try {
                out.onCompleted();
            } catch (RuntimeException ignored) {
            }
            out = null;
        }
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                channel.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            channel.shutdownNow();
        }
    }
}
