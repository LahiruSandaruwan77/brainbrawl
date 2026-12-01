package quiz.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import quiz.game.Question;
import quiz.game.QuestionSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A new question set for every game, loaded on one background thread.
 * Uses a scripted fake {@link QuestionSource}: no network, no files.
 */
@Timeout(30)
class QuizServerQuestionLoadingTest {

    private static final long NO_AUTO_START = 60_000L;

    /** One-question set; correct answer B; 2 s limit. */
    private static List<Question> set(String id) {
        return List.of(new Question(id, "Question " + id + "?", List.of("w", "right", "x", "y"), 1, 2));
    }

    // ── scripted fake source ──────────────────────────────────────────────

    /** What one load() call does. */
    private record Step(List<Question> questions, String error, CountDownLatch gate) {
        static Step ok(List<Question> qs)                      { return new Step(qs, null, null); }
        static Step fail(String why)                           { return new Step(null, why, null); }
        static Step okAfter(CountDownLatch gate, List<Question> qs) { return new Step(qs, null, gate); }
    }

    private static final class ScriptedSource implements QuestionSource {
        private final ConcurrentLinkedQueue<Step> steps = new ConcurrentLinkedQueue<>();
        final AtomicInteger loads = new AtomicInteger();
        final List<String> threadNames = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch interrupted = new CountDownLatch(1);
        volatile boolean cancelled;

        ScriptedSource(Step... script) { steps.addAll(List.of(script)); }

        @Override
        public List<Question> load() throws IOException {
            loads.incrementAndGet();
            threadNames.add(Thread.currentThread().getName());
            Step s = steps.poll();
            if (s == null) throw new IOException("script exhausted");
            if (s.gate() != null) {
                try {
                    s.gate().await();                    // a slow API call
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    throw new InterruptedIOException("interrupted");
                }
            }
            if (s.error() != null) throw new IOException(s.error());
            return s.questions();
        }

        @Override public String describe() { return "scripted"; }
        @Override public void cancel() { cancelled = true; }
    }

    // ── server + clients ──────────────────────────────────────────────────

    private QuizServer server;
    private Thread serverThread;
    private final List<TestClient> clients = new ArrayList<>();
    private final List<CountDownLatch> gates = new ArrayList<>();

    private void startServer(QuestionSource source, long lobbyWaitMs) throws IOException {
        server = new QuizServer(0, source, lobbyWaitMs);
        serverThread = new Thread(server, "quiz-server-under-test");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private CountDownLatch gate() {
        CountDownLatch g = new CountDownLatch(1);
        gates.add(g);
        return g;
    }

    private TestClient join(String name) throws IOException {
        TestClient c = new TestClient(server.getPort());
        clients.add(c);
        c.send("JOIN|" + name);
        assertEquals("WELCOME|" + name, c.readLine());
        return c;
    }

    /** One player plays a one-question game to the end (answers B, correct). */
    private static void playOneQuestionGame(TestClient c, String expectedId) throws IOException {
        String q = c.readLine();
        assertTrue(q.startsWith("QUESTION|" + expectedId + "|"), q);
        c.send("ANSWER|" + expectedId + "|B");
        assertEquals("RESULT|" + expectedId + "|B", c.readLine());
        assertTrue(c.readLine().startsWith("SCORES|"));
        assertTrue(c.readLine().startsWith("END|"));
    }

    private static void waitUntil(String what, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) fail("timed out waiting until " + what);
            Thread.sleep(20);
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        gates.forEach(CountDownLatch::countDown);       // never leave a loader blocked
        for (TestClient c : clients) c.close();
        if (server != null) server.close();
        if (serverThread != null) {
            serverThread.join(5_000);
            assertFalse(serverThread.isAlive(), "server thread should stop on close()");
        }
    }

    // ── tests ─────────────────────────────────────────────────────────────

    @Test
    void twoConsecutiveGamesGetDifferentSets() throws Exception {
        ScriptedSource src = new ScriptedSource(Step.ok(set("a1")), Step.ok(set("b1")), Step.ok(set("c1")));
        startServer(src, NO_AUTO_START);

        TestClient alice = join("alice");
        server.submitConsoleCommand("start");
        playOneQuestionGame(alice, "a1");

        waitUntil("the second set has been loaded", () -> src.loads.get() >= 2);
        TestClient bob = join("bob");
        server.submitConsoleCommand("start");
        playOneQuestionGame(bob, "b1");                  // new set, not a1 again

        waitUntil("the third set has been requested", () -> src.loads.get() >= 3);
        assertEquals(3, src.loads.get(), "exactly one load per game, no retries");
        // Every load, the startup one included, ran on the one loader thread.
        // (Changed: the startup load used to run on the constructing thread.
        // With session tokens it takes >= 5 s, so it moved to the loader thread.)
        assertEquals(List.of("question-loader", "question-loader", "question-loader"), src.threadNames);
    }

    // ── Startup load is in the background too ───────────────────────────

    @Test
    void serverAcceptsPlayersWhileTheFirstSetIsLoading() throws Exception {
        CountDownLatch slow = gate();
        ScriptedSource src = new ScriptedSource(Step.okAfter(slow, set("a1")));
        long t0 = System.nanoTime();
        startServer(src, NO_AUTO_START);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_000, "constructor must not wait for the load");

        TestClient alice = join("alice");                // accepted at once
        TestClient bob = join("bob");
        assertEquals(1, src.loads.get());
        slow.countDown();
        server.submitConsoleCommand("start");
        assertTrue(alice.readLine().startsWith("QUESTION|a1|"));
        assertTrue(bob.readLine().startsWith("QUESTION|a1|"));
    }

    @Test
    void consoleStartDuringTheStartupLoadWaitsForTheSet() throws Exception {
        CountDownLatch slow = gate();
        ScriptedSource src = new ScriptedSource(Step.okAfter(slow, set("a1")));
        startServer(src, NO_AUTO_START);

        TestClient alice = join("alice");
        server.submitConsoleCommand("start");            // remembered, not refused
        alice.assertSilentFor(500);
        TestClient bob = join("bob");                    // joining still works
        slow.countDown();
        assertTrue(alice.readLine().startsWith("QUESTION|a1|"));
        assertTrue(bob.readLine().startsWith("QUESTION|a1|"));
        assertEquals(1, src.loads.get(), "the waiting start did not trigger a second load");
    }

    @Test
    void lobbyTimerEndingDuringTheStartupLoadStartsWhenTheSetArrives() throws Exception {
        CountDownLatch slow = gate();
        ScriptedSource src = new ScriptedSource(Step.okAfter(slow, set("a1")));
        startServer(src, 300);

        TestClient alice = join("alice");
        TestClient bob = join("bob");                    // countdown (300 ms) ends during the load
        alice.assertSilentFor(800);
        slow.countDown();
        assertTrue(alice.readLine().startsWith("QUESTION|a1|"));
        assertTrue(bob.readLine().startsWith("QUESTION|a1|"));
    }

    @Test
    void shutdownDuringTheStartupLoadIsClean() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        ScriptedSource src = new ScriptedSource(Step.okAfter(never, set("a1")));
        startServer(src, NO_AUTO_START);
        waitUntil("the startup load has started", () -> src.loads.get() == 1);
        server.close();
        serverThread.join(5_000);
        assertFalse(serverThread.isAlive());
        assertTrue(server.isQuestionLoaderTerminated());
        assertTrue(src.interrupted.await(1, TimeUnit.SECONDS));
    }

    @Test
    void consoleStartWhileLoadingWaitsForTheNewSet() throws Exception {
        CountDownLatch slow = gate();
        ScriptedSource src = new ScriptedSource(Step.ok(set("a1")), Step.okAfter(slow, set("b1")));
        startServer(src, NO_AUTO_START);

        TestClient alice = join("alice");
        server.submitConsoleCommand("start");
        playOneQuestionGame(alice, "a1");
        waitUntil("the slow load has started", () -> src.loads.get() == 2);

        TestClient bob = join("bob");
        server.submitConsoleCommand("start");            // set not ready: remembered, not refused
        bob.assertSilentFor(500);                        // and never started with the old a1 set

        TestClient carol = join("carol");                // joining still works while it waits
        slow.countDown();                                // the set arrives

        String q = "QUESTION|b1|Question b1?|w|right|x|y|2";
        assertEquals(q, bob.readLine());
        assertEquals(q, carol.readLine());
    }

    @Test
    void lobbyTimerFiringWhileLoadingStartsWhenTheSetArrives() throws Exception {
        CountDownLatch slow = gate();
        ScriptedSource src = new ScriptedSource(Step.ok(set("a1")), Step.okAfter(slow, set("b1")));
        startServer(src, 300);

        TestClient alice = join("alice");
        server.submitConsoleCommand("start");
        playOneQuestionGame(alice, "a1");
        waitUntil("the slow load has started", () -> src.loads.get() == 2);

        TestClient bob = join("bob");
        TestClient carol = join("carol");                // countdown starts (300 ms)
        bob.assertSilentFor(800);                        // countdown is over, set is not ready

        slow.countDown();
        assertTrue(bob.readLine().startsWith("QUESTION|b1|"));
        assertTrue(carol.readLine().startsWith("QUESTION|b1|"));
    }

    @Test
    void pendingTimerStartIsDroppedIfPlayersLeftBeforeTheSetArrives() throws Exception {
        CountDownLatch slow = gate();
        ScriptedSource src = new ScriptedSource(Step.ok(set("a1")), Step.okAfter(slow, set("b1")));
        startServer(src, 300);

        TestClient alice = join("alice");
        server.submitConsoleCommand("start");
        playOneQuestionGame(alice, "a1");
        waitUntil("the slow load has started", () -> src.loads.get() == 2);

        TestClient bob = join("bob");
        TestClient carol = join("carol");
        bob.assertSilentFor(800);                        // timer fired; start pending
        carol.close();                                   // below MIN_PLAYERS: countdown cancelled
        Thread.sleep(300);

        slow.countDown();
        bob.assertSilentFor(800);                        // start conditions no longer hold

        server.submitConsoleCommand("start");            // a new request still works
        assertTrue(bob.readLine().startsWith("QUESTION|b1|"));
    }

    @Test
    void playersJoinPromptlyDuringASlowLoad() throws Exception {
        CountDownLatch slow = gate();
        ScriptedSource src = new ScriptedSource(Step.ok(set("a1")), Step.okAfter(slow, set("b1")));
        startServer(src, NO_AUTO_START);

        TestClient alice = join("alice");
        server.submitConsoleCommand("start");
        playOneQuestionGame(alice, "a1");
        waitUntil("the slow load has started", () -> src.loads.get() == 2);

        // The loader thread is blocked; the Selector thread must not be.
        for (String name : List.of("p1", "p2", "p3", "p4")) {
            long t0 = System.nanoTime();
            join(name);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms < 1_000, name + " waited " + ms + " ms for WELCOME during a load");
        }
        TestClient probe = new TestClient(server.getPort());
        clients.add(probe);
        probe.send("HELLO");
        assertEquals("ERROR|unknown command", probe.readLine());
        assertEquals(2, src.loads.get(), "still the one load in flight");
    }

    @Test
    void bothSourcesFailingKeepsServerRunningAndRetriesOnlyOnStart() throws Exception {
        ScriptedSource src = new ScriptedSource(
                Step.fail("API down and file missing"),      // startup
                Step.fail("still broken"),                   // first start request
                Step.ok(set("ok1")));                        // second start request
        startServer(src, NO_AUTO_START);                    // constructor does not throw

        TestClient alice = join("alice");                   // server is up
        Thread.sleep(500);
        assertEquals(1, src.loads.get(), "no retry without a start request");

        server.submitConsoleCommand("start");
        waitUntil("a retry on the start request", () -> src.loads.get() == 2);
        alice.assertSilentFor(600);                         // failed again: no game
        assertEquals(2, src.loads.get(), "no retry loop after a failure");

        server.submitConsoleCommand("start");
        assertTrue(alice.readLine().startsWith("QUESTION|ok1|"));
        assertEquals(3, src.loads.get());
    }

    @Test
    void lobbyCountdownRetriesOncePerCountdownAfterAFailure() throws Exception {
        ScriptedSource src = new ScriptedSource(
                Step.fail("down"),                           // startup
                Step.fail("down"),                           // countdown #1
                Step.ok(set("ok1")));                        // countdown #2 (restarted)
        startServer(src, 400);

        TestClient alice = join("alice");
        TestClient bob = join("bob");                       // countdown #1
        waitUntil("first retry", () -> src.loads.get() == 2);
        assertTrue(alice.readLine().startsWith("QUESTION|ok1|"), "the restarted countdown tried again");
        assertTrue(bob.readLine().startsWith("QUESTION|ok1|"));
        assertEquals(3, src.loads.get());
    }

    @Test
    void newSetIsLoadedAfterEveryoneLeavesMidGame() throws Exception {
        ScriptedSource src = new ScriptedSource(Step.ok(set("a1")), Step.ok(set("b1")));
        startServer(src, NO_AUTO_START);

        TestClient alice = join("alice");
        server.submitConsoleCommand("start");
        assertTrue(alice.readLine().startsWith("QUESTION|a1|"));
        alice.close();                                   // everyone left: reset

        waitUntil("a new set is loaded after the reset", () -> src.loads.get() == 2);
        TestClient dave = join("dave");
        server.submitConsoleCommand("start");
        assertTrue(dave.readLine().startsWith("QUESTION|b1|"));
    }

    @Test
    void cleanShutdownDuringALoad() throws Exception {
        CountDownLatch never = new CountDownLatch(1);    // not released: only an interrupt ends this load
        ScriptedSource src = new ScriptedSource(Step.ok(set("a1")), Step.okAfter(never, set("b1")));
        startServer(src, NO_AUTO_START);

        TestClient alice = join("alice");
        server.submitConsoleCommand("start");
        playOneQuestionGame(alice, "a1");
        waitUntil("the slow load has started", () -> src.loads.get() == 2);

        long t0 = System.nanoTime();
        server.close();
        serverThread.join(5_000);
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertFalse(serverThread.isAlive());
        assertTrue(server.isQuestionLoaderTerminated(), "loader thread must be stopped");
        assertTrue(src.interrupted.await(1, TimeUnit.SECONDS), "the load was interrupted");
        assertTrue(src.cancelled, "the source was asked to abort its request");
        assertTrue(ms < 3_000, "shutdown took " + ms + " ms");
    }

    @Test
    void closeBeforeRunStopsTheLoaderToo() throws Exception {
        server = new QuizServer(0, new ScriptedSource(Step.ok(set("a1"))), NO_AUTO_START);
        server.close();
        assertTrue(server.isQuestionLoaderTerminated());
    }

    // ── command options ───────────────────────────────────────────────────

    @Test
    void defaultOptionsUseApiThenLocalFile() {
        QuizServer.Options o = QuizServer.parseArgs(new String[0]);
        assertEquals(new QuizServer.Options(5050, null, false), o);
        assertEquals("Open Trivia Database, falling back to local question file",
                QuizServer.buildQuestionSource(o, new java.util.Random()).describe());
    }

    @Test
    void questionFileMeansThatFileOnly() {
        QuizServer.Options o = QuizServer.parseArgs(new String[] {"my-questions.txt"});
        assertEquals(new QuizServer.Options(5050, "my-questions.txt", false), o);
        assertEquals("file my-questions.txt",
                QuizServer.buildQuestionSource(o, new java.util.Random()).describe());
    }

    @Test
    void offlineSkipsTheApi() {
        QuizServer.Options o = QuizServer.parseArgs(new String[] {"--offline"});
        assertEquals(new QuizServer.Options(5050, null, true), o);
        assertEquals("local question file", QuizServer.buildQuestionSource(o, new java.util.Random()).describe());
    }

    @Test
    void portStillWorksAloneAndInAnyOrder() {
        assertEquals(new QuizServer.Options(6000, null, false), QuizServer.parseArgs(new String[] {"6000"}));
        assertEquals(new QuizServer.Options(6000, "q.txt", false), QuizServer.parseArgs(new String[] {"6000", "q.txt"}));
        assertEquals(new QuizServer.Options(6000, "q.txt", false), QuizServer.parseArgs(new String[] {"q.txt", "6000"}));
        assertEquals(new QuizServer.Options(6000, null, true), QuizServer.parseArgs(new String[] {"--offline", "6000"}));
    }

    @Test
    void fileWithOfflineIsStillThatFileOnly() {
        QuizServer.Options o = QuizServer.parseArgs(new String[] {"q.txt", "--offline"});
        assertEquals("file q.txt", QuizServer.buildQuestionSource(o, new java.util.Random()).describe());
    }

    @Test
    void unknownOptionIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> QuizServer.parseArgs(new String[] {"--online"}));
        assertTrue(e.getMessage().contains("--online"));
        assertTrue(e.getMessage().contains("Usage"));
    }

    // ── tiny blocking test client ─────────────────────────────────────────

    private static final class TestClient implements AutoCloseable {
        private final Socket socket;
        private final BufferedReader in;
        private final OutputStream out;

        TestClient(int port) throws IOException {
            socket = new Socket("localhost", port);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(6_000);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = socket.getOutputStream();
        }

        void send(String line) throws IOException {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        String readLine() throws IOException {
            try {
                return in.readLine();
            } catch (SocketTimeoutException e) {
                throw new AssertionError("timed out waiting for a line from the server", e);
            }
        }

        void assertSilentFor(int millis) throws IOException {
            socket.setSoTimeout(millis);
            try {
                fail("expected no message, got: " + in.readLine());
            } catch (SocketTimeoutException expected) {
                // nothing arrived: good
            } finally {
                socket.setSoTimeout(6_000);
            }
        }

        @Override
        public void close() {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }
}
