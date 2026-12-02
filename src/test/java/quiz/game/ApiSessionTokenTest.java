package quiz.game;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Category and session-token behaviour of {@link ApiQuestionSource}, against
 * {@link TestHttpServer} on 127.0.0.1 only. The clock is fake: the sleeper
 * advances it, so the 5 s spacing is checked without waiting.
 */
@Timeout(20)
class ApiSessionTokenTest {

    private static final String SAMPLE = TestHttpServer.sampleJson();
    private static final String Q = "/api.php?amount=10&category=18&type=multiple&encode=url3986";
    private static final String TOKEN_REQUEST = "/api_token.php?command=request";

    private TestHttpServer http;
    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final List<Long> sleeps = new ArrayList<>();
    private ApiQuestionSource src;

    @BeforeEach
    void setUp() throws IOException {
        http = new TestHttpServer(TestHttpServer.Reply.ok(SAMPLE));
        http.setClock(clock::get);
        src = new ApiQuestionSource(http.url(), true, new Random(1), clock::get,
                ms -> { sleeps.add(ms); clock.addAndGet(ms); }, 2_000);
    }

    @AfterEach
    void tearDown() {
        http.close();
    }

    /** Between loads, a game passes (well over 5 s). */
    private void aGamePasses() {
        clock.addAndGet(60_000);
    }

    private void assertCallsAtLeastFiveSecondsApart() {
        List<Long> t = List.copyOf(http.times);
        for (int i = 1; i < t.size(); i++) {
            assertTrue(t.get(i) - t.get(i - 1) >= 5_000,
                    "calls " + (i - 1) + " and " + i + " only " + (t.get(i) - t.get(i - 1)) + " ms apart: " + http.log);
        }
    }

    // ── Category ─────────────────────────────────────────────────────────

    @Test
    void questionRequestAsksForComputerScienceOnly() throws IOException {
        assertEquals(18, ApiQuestionSource.CATEGORY_COMPUTERS);
        src.load();
        String q = http.log.get(1);
        assertTrue(q.startsWith("/api.php?"), q);
        for (String p : List.of("amount=10", "category=18", "type=multiple", "encode=url3986")) {
            assertTrue(q.contains(p), "missing " + p + " in " + q);
        }
    }

    @Test
    void categoryIsAlsoSentWithoutTokens() throws IOException {
        ApiQuestionSource noToken = new ApiQuestionSource(http.url(), new Random(1), clock::get, ms -> { }, 2_000);
        noToken.load();
        assertEquals(List.of(Q), http.log, "one call, no token request");
    }

    // ── Token request and reuse ──────────────────────────────────────────

    @Test
    void tokenIsRequestedOnceThenReused() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        src.load();
        aGamePasses();
        src.load();
        aGamePasses();
        src.load();
        assertEquals(List.of(TOKEN_REQUEST, Q + "&token=tokA", Q + "&token=tokA", Q + "&token=tokA"), http.log);
    }

    @Test
    void tokenIsNeverPrinted() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("secretTok123"));
        PrintStream old = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            src.load();
        } finally {
            System.setOut(old);
        }
        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("session token"), out);
        assertFalse(out.contains("secretTok123"), "token leaked to the log: " + out);
    }

    // ── response_code 3: token not found ─────────────────────────────────

    @Test
    void code3GetsANewTokenAndTriesAgain() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.tokenScript.add(TestHttpServer.Reply.token("tokB"));
        http.apiScript.add(TestHttpServer.Reply.code(3));
        assertEquals(3, src.load().size());
        assertEquals(List.of(TOKEN_REQUEST, Q + "&token=tokA", TOKEN_REQUEST, Q + "&token=tokB"), http.log);
        assertCallsAtLeastFiveSecondsApart();
    }

    @Test
    void code3TwiceGivesUpThenALaterLoadRecovers() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.tokenScript.add(TestHttpServer.Reply.token("tokB"));
        http.tokenScript.add(TestHttpServer.Reply.token("tokC"));
        http.apiScript.add(TestHttpServer.Reply.code(3));
        http.apiScript.add(TestHttpServer.Reply.code(3));

        IOException e = assertThrows(IOException.class, src::load);
        assertTrue(e.getMessage().contains("response_code 3"), e.getMessage());
        assertEquals(2, http.requests.get(), "bounded: two question requests, then give up");

        aGamePasses();
        assertEquals(3, src.load().size());
        assertEquals(List.of(TOKEN_REQUEST, Q + "&token=tokA", TOKEN_REQUEST, Q + "&token=tokB",
                             TOKEN_REQUEST, Q + "&token=tokC"), http.log);
    }

    // ── response_code 4: token exhausted ─────────────────────────────────

    @Test
    void code4ResetsTheTokenAndTriesAgain() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));     // reset reply
        http.apiScript.add(TestHttpServer.Reply.code(4));
        assertEquals(3, src.load().size());
        assertEquals(List.of(TOKEN_REQUEST, Q + "&token=tokA",
                             "/api_token.php?command=reset&token=tokA", Q + "&token=tokA"), http.log);
        assertCallsAtLeastFiveSecondsApart();
    }

    @Test
    void code4TwiceGivesUpThenALaterLoadResetsAgain() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.apiScript.add(TestHttpServer.Reply.code(4));
        http.apiScript.add(TestHttpServer.Reply.code(4));
        http.apiScript.add(TestHttpServer.Reply.code(4));
        http.setTokenReply(TestHttpServer.Reply.token("tokA"));       // every reset succeeds

        assertThrows(IOException.class, src::load);
        assertEquals(2, http.requests.get(), "bounded: two question requests, then give up");

        aGamePasses();
        assertEquals(3, src.load().size());
        assertEquals(List.of(
                TOKEN_REQUEST, Q + "&token=tokA", "/api_token.php?command=reset&token=tokA", Q + "&token=tokA",
                Q + "&token=tokA", "/api_token.php?command=reset&token=tokA", Q + "&token=tokA"), http.log);
    }

    @Test
    void code1WithATokenIsTreatedAsAnExhaustedPool() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.apiScript.add(TestHttpServer.Reply.code(1));
        assertEquals(3, src.load().size());
        assertEquals("/api_token.php?command=reset&token=tokA", http.log.get(2));
    }

    @Test
    void otherCodesFailAtOnceWithoutTokenCalls() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.apiScript.add(TestHttpServer.Reply.code(5));             // rate limit: no retry
        IOException e = assertThrows(IOException.class, src::load);
        assertTrue(e.getMessage().contains("response_code 5"), e.getMessage());
        assertEquals(List.of(TOKEN_REQUEST, Q + "&token=tokA"), http.log);
    }

    // ── Token failures: fetch without a token ────────────────────────────

    @Test
    void tokenRequestFailureFetchesWithoutATokenAndRetriesNextLoad() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.status(500));
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        assertEquals(3, src.load().size(), "still gets questions");
        aGamePasses();
        src.load();
        assertEquals(List.of(TOKEN_REQUEST, Q, TOKEN_REQUEST, Q + "&token=tokA"), http.log);
    }

    @Test
    void badTokenRepliesCountAsFailures() throws IOException {
        for (TestHttpServer.Reply bad : List.of(
                TestHttpServer.Reply.ok("not json"),
                TestHttpServer.Reply.ok("{\"response_code\":2,\"token\":\"x\"}"),
                TestHttpServer.Reply.ok("{\"response_code\":0}"),
                TestHttpServer.Reply.ok("{\"response_code\":0,\"token\":\"a&b=c\"}"))) {
            http.log.clear();
            http.tokenScript.add(bad);
            ApiQuestionSource s = new ApiQuestionSource(http.url(), true, new Random(1), clock::get,
                    ms -> clock.addAndGet(ms), 2_000);
            assertEquals(3, s.load().size(), bad.body());
            assertEquals(List.of(TOKEN_REQUEST, Q), http.log, bad.body());
            aGamePasses();
        }
    }

    @Test
    void resetFailureFetchesWithoutAToken() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.tokenScript.add(TestHttpServer.Reply.status(503));       // reset fails
        http.apiScript.add(TestHttpServer.Reply.code(4));
        assertEquals(3, src.load().size());
        assertEquals(List.of(TOKEN_REQUEST, Q + "&token=tokA", "/api_token.php?command=reset&token=tokA", Q),
                http.log);
    }

    @Test
    void tokenServerDownStillFallsBackCleanly() throws IOException {
        // Whole API down: token request fails, then the question request fails too.
        ApiQuestionSource down = new ApiQuestionSource(TestHttpServer.refusedUrl(), true, new Random(1),
                clock::get, ms -> clock.addAndGet(ms), 1_000);
        List<Question> file = List.of(new Question("it01", "From the file?", List.of("a", "b", "c", "d"), 0, 10));
        QuestionSource local = new QuestionSource() {
            @Override public List<Question> load() { return file; }
            @Override public String describe() { return "local"; }
        };
        assertEquals(file, new FallbackQuestionSource(down, local).load());
    }

    @Test
    void giveUpAfterBoundedAttemptsFallsBackToTheFile() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.setTokenReply(TestHttpServer.Reply.token("tokA"));
        http.apiScript.add(TestHttpServer.Reply.code(4));
        http.apiScript.add(TestHttpServer.Reply.code(4));
        List<Question> file = List.of(new Question("it01", "From the file?", List.of("a", "b", "c", "d"), 0, 10));
        QuestionSource local = new QuestionSource() {
            @Override public List<Question> load() { return file; }
            @Override public String describe() { return "local"; }
        };
        assertEquals(file, new FallbackQuestionSource(src, local).load());
    }

    // ── Spacing: every call, token calls included ────────────────────────

    @Test
    void everyCallIsAtLeastFiveSecondsAfterThePreviousOne() throws IOException {
        http.tokenScript.add(TestHttpServer.Reply.token("tokA"));
        http.tokenScript.add(TestHttpServer.Reply.token("tokB"));
        http.tokenScript.add(TestHttpServer.Reply.token("tokB"));     // reset reply
        http.apiScript.add(TestHttpServer.Reply.code(3));
        http.apiScript.add(TestHttpServer.Reply.ok(SAMPLE));
        http.apiScript.add(TestHttpServer.Reply.code(4));

        src.load();                                     // token, q(3), token, q
        clock.addAndGet(1_000);                         // next load comes quickly
        src.load();                                     // q(4), reset, q

        assertEquals(7, http.log.size(), http.log.toString());
        assertCallsAtLeastFiveSecondsApart();
        assertEquals(5_000L, sleeps.get(0), "the first question request waits 5 s after the token request");
        assertEquals(4_000L, sleeps.get(3), "counted from the previous call, not the previous load");
    }
}
