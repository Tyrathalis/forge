package forge.ai.anvil;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import forge.anvil.V2GrpcTransport;
import forge.anvil.bridge.v2.Answer;
import forge.anvil.bridge.v2.Ask;
import forge.anvil.bridge.v2.FaultReason;
import forge.anvil.bridge.v2.Picks;
import forge.anvil.bridge.v2.Sampling;
import forge.anvil.bridge.v2.SeatBridgeGrpc;
import forge.anvil.bridge.v2.ServerHello;
import forge.anvil.bridge.v2.ServerMsg;
import forge.anvil.bridge.v2.WorkerMsg;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

/**
 * v2's wire client (Anvil O-096; anvil/v2/contract/wire.proto). The session's logic is tested on a transport
 * that is scripted in the test, and the gRPC transport on a scripted server. What is pinned: an ask carries
 * every record of the frame since the last message and the cursor counts them; a fault is no loss and a loss is
 * no fault; a reply the ask does not take is the fault `invalid_reply`; and an answer that comes after its
 * deadline is never read as the answer to another ask.
 */
public class V2WireTest {

    private static byte[] line(final String s) {
        return (s + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static V2Ask ask(final String form, final int options) {
        final V2Ask a = new V2Ask("chooseSingleEntityForEffect()", form);
        for (int i = 0; i < options; i++) {
            a.opts.add("{\"id\":{\"e\":" + i + "}}");
        }
        return a;
    }

    /** A transport whose every ask is answered by the test, with the count the server would hold. */
    private static final class Scripted implements V2Wire.Transport {
        final List<String> sent = new ArrayList<>();
        final List<Long> firsts = new ArrayList<>();
        V2Wire.Reply next;
        boolean right = true;       // whether the reply's count is set to the true one
        boolean alive = true;
        String closeError;
        int drops;
        int connects;

        @Override
        public String connect(final int iv, final int sv, final String catalogue) {
            connects++;
            return null;
        }

        @Override
        public String open(final String gameId, final byte[] gameRecord) {
            sent.add("open:" + new String(gameRecord, StandardCharsets.UTF_8));
            return null;
        }

        @Override
        public V2Wire.Reply ask(final String gameId, final long seq, final byte[] records, final long first) {
            final String text = new String(records, StandardCharsets.UTF_8);
            sent.add("ask:" + text);
            firsts.add(first);
            final V2Wire.Reply r = next;
            if (right && r.lost == null) {
                r.held = "record".equals(r.fault) ? first : first + text.split("\n").length;
            }
            return r;
        }

        @Override
        public String close(final String gameId, final byte[] records, final long first) {
            if (closeError != null) {
                return closeError;
            }
            sent.add("close:" + new String(records, StandardCharsets.UTF_8));
            firsts.add(first);
            return null;
        }

        @Override
        public boolean alive() {
            return alive;
        }

        @Override
        public void drop() {
            drops++;
        }

        @Override
        public boolean draining() {
            return false;
        }
    }

    private static V2Wire.Reply picks(final Integer... picks) {
        final V2Wire.Reply r = new V2Wire.Reply();
        r.picks = List.of(picks);
        r.logp = new double[] {-0.5};
        return r;
    }

    private static V2Wire.Reply fault(final String why) {
        final V2Wire.Reply r = new V2Wire.Reply();
        r.fault = why;
        return r;
    }

    private static V2Wire game(final Scripted t) {
        final V2Wire w = new V2Wire(t, "test");
        AssertJUnit.assertNull(w.connect());
        w.start("g0");
        w.wrote(line("{\"k\":\"game\"}"));
        return w;
    }

    @Test
    public void anAskCarriesEveryRecordSinceTheLastMessageAndTheCursorCountsThem() {
        final Scripted t = new Scripted();
        final V2Wire w = game(t);
        final V2Answerer seat = w.seat();
        w.wrote(line("{\"k\":\"ev\",\"c\":0}"));
        w.wrote(line("{\"k\":\"dec\",\"s\":0}"));
        t.next = picks(2);
        AssertJUnit.assertEquals(List.of(2), seat.answer(null, null, ask("one", 3), 0));
        AssertJUnit.assertEquals(-0.5, seat.logp()[0], 0.0);
        w.wrote(line("{\"k\":\"ret\",\"s\":0}"));
        w.wrote(line("{\"k\":\"dec\",\"s\":1}"));
        t.next = picks(0);
        AssertJUnit.assertEquals(List.of(0), seat.answer(null, null, ask("one", 3), 1));
        w.wrote(line("{\"k\":\"ret\",\"s\":1}"));
        w.wrote(line("{\"k\":\"end\"}"));
        w.end();
        AssertJUnit.assertEquals(List.of("open:{\"k\":\"game\"}\n",
                "ask:{\"k\":\"ev\",\"c\":0}\n{\"k\":\"dec\",\"s\":0}\n",
                "ask:{\"k\":\"ret\",\"s\":0}\n{\"k\":\"dec\",\"s\":1}\n",
                "close:{\"k\":\"ret\",\"s\":1}\n{\"k\":\"end\"}\n"), t.sent);
        AssertJUnit.assertEquals("the game record is the first, and each message names its first record's place",
                List.of(1L, 3L, 5L), t.firsts);
        AssertJUnit.assertNull(w.lost());
        AssertJUnit.assertTrue(w.ready());
    }

    @Test
    public void aFaultIsNoLossAndARecordFaultEndsTheGamesAsks() {
        final Scripted t = new Scripted();
        final V2Wire w = game(t);
        final V2Answerer seat = w.seat();
        w.wrote(line("{\"k\":\"dec\",\"s\":0}"));
        t.next = fault("unfit");
        AssertJUnit.assertNull(seat.answer(null, null, ask("one", 3), 0));
        AssertJUnit.assertEquals("unfit", seat.fault());
        AssertJUnit.assertNull("a fault voids nothing", seat.lost());

        w.wrote(line("{\"k\":\"dec\",\"s\":1}"));
        t.next = fault("record");
        AssertJUnit.assertNull(seat.answer(null, null, ask("one", 3), 1));
        AssertJUnit.assertEquals("record", seat.fault());
        AssertJUnit.assertNull("the server reads the game no further, and the game is not void for it", seat.lost());

        final int asked = t.sent.size();
        w.wrote(line("{\"k\":\"dec\",\"s\":2}"));
        t.next = picks(1);
        AssertJUnit.assertNull(seat.answer(null, null, ask("one", 3), 2));
        AssertJUnit.assertEquals("record", seat.fault());
        AssertJUnit.assertEquals("no later ask of the game is sent", asked, t.sent.size());

        w.wrote(line("{\"k\":\"dec\",\"s\":3}"));
        AssertJUnit.assertNull("an ask whose record was not written is not sent", seat.answer(null, null, ask("one", 3), -1));
        AssertJUnit.assertEquals("record", seat.fault());
    }

    /** The review of 12-19, F1: a server that holds nothing of a game answers `record` with a count of 0, and
     *  that is the contract's fault, whatever the count. */
    @Test
    public void aRecordFaultIsAFaultWhateverCountTheServerHolds() {
        for (final long held : new long[] {0, 1, 5, 99}) {
            final Scripted t = new Scripted();
            final V2Wire w = game(t);
            final V2Answerer seat = w.seat();
            w.wrote(line("{\"k\":\"dec\",\"s\":0}"));
            t.right = false;
            t.next = fault("record");
            t.next.held = held;
            AssertJUnit.assertNull(seat.answer(null, null, ask("one", 3), 0));
            AssertJUnit.assertEquals("record", seat.fault());
            AssertJUnit.assertNull("held " + held, seat.lost());
            AssertJUnit.assertTrue(w.ready());
            AssertJUnit.assertEquals(0, t.drops);
        }
    }

    /** The review of 12-19, F3 and F4: a close that cannot be sent is counted and the game stands, and a
     *  stream that ended between games costs no game. */
    @Test
    public void aCloseThatIsNotSentIsCountedAndAStreamThatEndedBetweenGamesCostsNoGame() {
        final Scripted t = new Scripted();
        final V2Wire w = game(t);
        w.wrote(line("{\"k\":\"dec\",\"s\":0}"));
        t.next = picks(1);
        AssertJUnit.assertEquals(List.of(1), w.seat().answer(null, null, ask("one", 3), 0));
        t.closeError = "stream: gone";
        w.wrote(line("{\"k\":\"end\"}"));
        w.end();
        AssertJUnit.assertNull("every answer of the game was the server's: it stands", w.lost());
        AssertJUnit.assertEquals(1, w.lostCloses());
        AssertJUnit.assertEquals(0, w.lostGames());
        AssertJUnit.assertFalse("the session is over all the same", w.ready());

        t.closeError = null;
        AssertJUnit.assertNull(w.connect());
        w.check();
        AssertJUnit.assertTrue("a stream that answers its ping is kept", w.ready());
        t.alive = false;
        w.check();
        AssertJUnit.assertFalse("one that does not is ended before a game is opened on it", w.ready());
        AssertJUnit.assertEquals(0, w.lostGames());
    }

    @Test
    public void aCountTheServerDoesNotShareVoidsTheGameAndTheNextGameHasANewSession() {
        final Scripted t = new Scripted();
        final V2Wire w = game(t);
        final V2Answerer seat = w.seat();
        w.wrote(line("{\"k\":\"dec\",\"s\":0}"));
        t.right = false;
        t.next = picks(1);
        t.next.held = 7;
        AssertJUnit.assertNull(seat.answer(null, null, ask("one", 3), 0));
        AssertJUnit.assertEquals("cursor", seat.lost());
        AssertJUnit.assertFalse("the session is over", w.ready());
        AssertJUnit.assertEquals(1, t.drops);
        w.wrote(line("{\"k\":\"dec\",\"s\":1}"));
        final int asked = t.sent.size();
        AssertJUnit.assertNull(seat.answer(null, null, ask("one", 3), 1));
        AssertJUnit.assertEquals("nothing more of a void game is sent", asked, t.sent.size());
        w.end();
        AssertJUnit.assertEquals("a void game sends no close", asked, t.sent.size());

        t.right = true;
        AssertJUnit.assertNull(w.connect());
        w.start("g1");
        w.wrote(line("{\"k\":\"game\"}"));
        w.wrote(line("{\"k\":\"dec\",\"s\":0}"));
        t.next = picks(1);
        AssertJUnit.assertEquals(List.of(1), w.seat().answer(null, null, ask("one", 3), 0));
        AssertJUnit.assertNull(w.lost());
        AssertJUnit.assertEquals(1, w.lostGames());
    }

    @Test
    public void aReplyTheAskDoesNotTakeIsTheFaultInvalidReply() {
        final Scripted t = new Scripted();
        final V2Wire w = game(t);
        final V2Answerer seat = w.seat();
        final V2Ask set = ask("set", 3);
        set.min = 1;
        set.max = 2;
        final V2Ask number = V2Ask.number("chooseNumber()", 2, 5);
        final Object[][] cases = {
                {ask("one", 3), picks(3)}, {ask("one", 3), picks(-1)}, {ask("one", 3), picks(0, 1)},
                {ask("one", 3), picks()}, {set, picks()}, {set, picks(0, 0)}, {set, picks(0, 1, 2)},
                {ask("order", 3), picks(0, 1)}, {ask("order", 3), picks(0, 1, 1)}, {number, picks(2)},
                {ask("one", 3), new V2Wire.Reply()}};
        int s = 0;
        for (final Object[] c : cases) {
            w.wrote(line("{\"k\":\"dec\",\"s\":" + s + "}"));
            t.next = (V2Wire.Reply) c[1];
            AssertJUnit.assertNull("case " + s, seat.answer(null, null, (V2Ask) c[0], s));
            AssertJUnit.assertEquals("case " + s, "invalid_reply", seat.fault());
            AssertJUnit.assertNull("case " + s, seat.lost());
            s++;
        }
        for (final long n : new long[] {1, 6, Long.MAX_VALUE}) {
            w.wrote(line("{\"k\":\"dec\",\"s\":" + s + "}"));
            t.next = new V2Wire.Reply();
            t.next.number = n;
            AssertJUnit.assertNull(seat.answer(null, null, number, s++));
            AssertJUnit.assertEquals("invalid_reply", seat.fault());
        }
        w.wrote(line("{\"k\":\"dec\",\"s\":" + s + "}"));
        t.next = new V2Wire.Reply();
        t.next.number = 5L;
        AssertJUnit.assertEquals(List.of(5), seat.answer(null, null, number, s++));
        set.rep = true;
        w.wrote(line("{\"k\":\"dec\",\"s\":" + s + "}"));
        t.next = picks(0, 0);
        AssertJUnit.assertEquals("an ask that repeats takes an option twice", List.of(0, 0),
                seat.answer(null, null, set, s));
    }

    // ------------------------------------------------------------------
    // the gRPC transport, on a scripted server

    private Server server;
    private V2GrpcTransport transport;
    private final ScheduledExecutorService later = Executors.newSingleThreadScheduledExecutor();

    private V2GrpcTransport serve(final String catalogue, final BiConsumer<Ask, StreamObserver<ServerMsg>> onAsk)
            throws Exception {
        final SeatBridgeGrpc.SeatBridgeImplBase svc = new SeatBridgeGrpc.SeatBridgeImplBase() {
            @Override
            public StreamObserver<WorkerMsg> session(final StreamObserver<ServerMsg> resp) {
                return new StreamObserver<WorkerMsg>() {
                    @Override
                    public void onNext(final WorkerMsg msg) {
                        if (msg.hasHello() && !msg.getHello().getCatalogueSha256().equals(catalogue)) {
                            resp.onError(Status.FAILED_PRECONDITION.withDescription("another catalogue")
                                    .asRuntimeException());
                        } else if (msg.hasHello()) {
                            resp.onNext(ServerMsg.newBuilder().setHello(ServerHello.newBuilder()
                                    .setInterfaceVersion(msg.getHello().getInterfaceVersion())
                                    .setCatalogueSha256(catalogue).setDefaultDeadlineMs(300)).build());
                        } else if (msg.hasPing()) {
                            resp.onNext(ServerMsg.newBuilder().setPing(msg.getPing()).build());
                        } else if (msg.hasAsk()) {
                            onAsk.accept(msg.getAsk(), resp);
                        }
                    }

                    @Override
                    public void onError(final Throwable t) {
                    }

                    @Override
                    public void onCompleted() {
                        resp.onCompleted();
                    }
                };
            }
        };
        server = ServerBuilder.forPort(0).addService(svc).build().start();
        transport = new V2GrpcTransport("localhost", server.getPort(), "test", "test");
        return transport;
    }

    @AfterMethod
    public void tearDown() throws Exception {
        if (transport != null) {
            transport.shutdown();
            transport = null;
        }
        if (server != null) {
            server.shutdownNow();
            server.awaitTermination(2, TimeUnit.SECONDS);
            server = null;
        }
    }

    private static ServerMsg answer(final Ask ask, final int pick) {
        return ServerMsg.newBuilder().setAnswer(Answer.newBuilder().setGameId(ask.getGameId()).setSeq(ask.getSeq())
                .setPicks(Picks.newBuilder().addIndices(pick)).setHeld(ask.getFirst() + 1)
                .setSampling(Sampling.newBuilder().addLogp(-0.25).setTemperature(0.5).setGreedy(true))).build();
    }

    @Test
    public void anAnswerComesBackWholeAndAFaultByItsName() throws Exception {
        final V2GrpcTransport t = serve("cat", (ask, resp) -> resp.onNext(ask.getSeq() == 0 ? answer(ask, 2)
                : ServerMsg.newBuilder().setAnswer(Answer.newBuilder().setGameId(ask.getGameId())
                        .setSeq(ask.getSeq()).setFault(FaultReason.MODEL_ERROR).setHeld(9)).build()));
        AssertJUnit.assertNull(t.connect(4, 4, "cat"));
        AssertJUnit.assertNull(t.open("g0", line("{}")));
        final V2Wire.Reply r = t.ask("g0", 0, line("{}"), 1);
        AssertJUnit.assertNull(r.lost);
        AssertJUnit.assertEquals(List.of(2), r.picks);
        AssertJUnit.assertEquals(2, r.held);
        AssertJUnit.assertEquals(-0.25, r.logp[0], 0.0);
        AssertJUnit.assertEquals(0.5, r.temp, 0.0);
        AssertJUnit.assertTrue(r.greedy);
        final V2Wire.Reply f = t.ask("g0", 1, line("{}"), 2);
        AssertJUnit.assertEquals("model_error", f.fault);
        AssertJUnit.assertEquals(9, f.held);
        AssertJUnit.assertNull(f.lost);
    }

    @Test
    public void aStreamIsAliveWhileItsServerAnswersAPingAndNotAfter() throws Exception {
        final V2GrpcTransport t = serve("cat", (ask, resp) -> resp.onNext(answer(ask, 1)));
        AssertJUnit.assertNull(t.connect(4, 4, "cat"));
        AssertJUnit.assertTrue(t.alive());
        AssertJUnit.assertTrue(t.alive());
        AssertJUnit.assertEquals("a ping leaves nothing an ask would read", List.of(1),
                t.ask("g0", 0, line("{}"), 1).picks);
        server.shutdownNow();
        server.awaitTermination(2, TimeUnit.SECONDS);
        AssertJUnit.assertFalse(t.alive());
    }

    @Test
    public void aServerWithAnotherCatalogueGivesNoSession() throws Exception {
        final V2GrpcTransport t = serve("cat", (ask, resp) -> { });
        final String err = t.connect(4, 4, "another");
        AssertJUnit.assertNotNull(err);
        AssertJUnit.assertTrue(err, err.contains("another catalogue"));
        AssertJUnit.assertNotNull("with no session nothing is sent", t.open("g0", line("{}")));
    }

    @Test
    public void anAnswerAfterItsDeadlineIsALossAndIsNeverReadAsALaterAsksAnswer() throws Exception {
        final V2GrpcTransport t = serve("cat", (ask, resp) -> {
            if (ask.getSeq() == 0) {
                later.schedule(() -> {
                    try {
                        resp.onNext(answer(ask, 2));    // right, and late
                    } catch (RuntimeException ignored) {
                    }
                }, 700, TimeUnit.MILLISECONDS);
            } else {
                resp.onNext(answer(ask, 1));
            }
        });
        AssertJUnit.assertNull(t.connect(4, 4, "cat"));
        final V2Wire.Reply lost = t.ask("g0", 0, line("{}"), 1);
        AssertJUnit.assertNotNull(lost.lost);
        AssertJUnit.assertTrue(lost.lost, lost.lost.startsWith("deadline"));
        // the session's logic drops the stream on a loss and opens another for the next game
        t.drop();
        AssertJUnit.assertNull(t.connect(4, 4, "cat"));
        Thread.sleep(600);      // the late answer has been sent by now, on the stream that was dropped
        final V2Wire.Reply next = t.ask("g1", 5, line("{}"), 1);
        AssertJUnit.assertNull(next.lost);
        AssertJUnit.assertEquals("the new game's own answer", List.of(1), next.picks);
    }

    @Test
    public void anAnswerToAnotherAskAndAStreamTheServerEndsAreLosses() throws Exception {
        final V2GrpcTransport t = serve("cat", (ask, resp) -> {
            if (ask.getSeq() == 0) {
                resp.onNext(ServerMsg.newBuilder().setAnswer(Answer.newBuilder().setGameId(ask.getGameId())
                        .setSeq(41).setPicks(Picks.newBuilder().addIndices(0))).build());
            } else {
                resp.onError(Status.UNAVAILABLE.withDescription("going away").asRuntimeException());
            }
        });
        AssertJUnit.assertNull(t.connect(4, 4, "cat"));
        final V2Wire.Reply wrong = t.ask("g0", 0, line("{}"), 1);
        AssertJUnit.assertTrue(String.valueOf(wrong.lost), wrong.lost != null && wrong.lost.startsWith("desync"));
        t.drop();
        AssertJUnit.assertNull(t.connect(4, 4, "cat"));
        final V2Wire.Reply ended = t.ask("g0", 1, line("{}"), 1);
        AssertJUnit.assertTrue(String.valueOf(ended.lost), ended.lost != null && ended.lost.startsWith("stream"));
        AssertJUnit.assertNotNull("a stream that has ended takes no more", t.open("g1", line("{}")));
    }
}
