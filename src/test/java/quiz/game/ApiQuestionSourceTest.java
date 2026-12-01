package quiz.game;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import quiz.common.Message;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link ApiQuestionSource}. No test calls the real API: parsing uses
 * sample JSON and HTTP tests use {@link TestHttpServer} on 127.0.0.1.
 */
@Timeout(20)
class ApiQuestionSourceTest {

    private static final String SAMPLE = TestHttpServer.sampleJson();

    private TestHttpServer http;

    @AfterEach
    void stopHttp() {
        if (http != null) http.close();
    }

    /** A source that never sleeps and reads the clock from {@code clock}. */
    private static ApiQuestionSource source(String url, Random random, AtomicLong clock, List<Long> sleeps, int timeoutMs) {
        return new ApiQuestionSource(url, random, clock::get, ms -> { sleeps.add(ms); clock.addAndGet(ms); }, timeoutMs);
    }

    private static ApiQuestionSource offlineSource(long seed) {
        return source("http://127.0.0.1:1/unused", new Random(seed), new AtomicLong(), new ArrayList<>(), 500);
    }

    private static String correctText(Question q) {
        return q.options().get(q.correctIndex());
    }

    // ── Parsing sample JSON ──────────────────────────────────────────────

    @Test
    void parsesSampleJsonIntoQuestions() throws IOException {
        List<Question> qs = offlineSource(1).parse(SAMPLE);
        assertEquals(3, qs.size());

        Question q1 = qs.get(0);
        assertEquals("In C++, what is 1+1?", q1.text());
        assertEquals("2", correctText(q1));
        assertEquals(Set.of("2", "11", "1+1", "0"), Set.copyOf(q1.options()));
        assertEquals(10, q1.timeLimitSec(), "easy = 10 s");

        Question q2 = qs.get(1);
        assertEquals("Which Pokémon is number 25 in the Pokédex?", q2.text());
        assertEquals("Pikachu", correctText(q2));
        assertTrue(q2.options().contains("Évoli"));
        assertTrue(q2.options().contains("東京 🎉"));
        assertEquals(12, q2.timeLimitSec(), "medium = 12 s");

        Question q3 = qs.get(2);
        assertEquals(15, q3.timeLimitSec(), "hard = 15 s");
    }

    @Test
    void urlDecodingKeepsPlusAndDecodesUtf8() {
        assertEquals("1+1", ApiQuestionSource.percentDecode("1+1"), "a literal + is not a space in RFC 3986");
        assertEquals("C++", ApiQuestionSource.percentDecode("C%2B%2B"));
        assertEquals("a b", ApiQuestionSource.percentDecode("a%20b"));
        assertEquals("Pokémon", ApiQuestionSource.percentDecode("Pok%C3%A9mon"));
        assertEquals("Ünïcødé", ApiQuestionSource.percentDecode("%C3%9Cn%C3%AFc%C3%B8d%C3%A9"));
        assertEquals("東京", ApiQuestionSource.percentDecode("%E6%9D%B1%E4%BA%AC"));
        assertEquals("🎉", ApiQuestionSource.percentDecode("%F0%9F%8E%89"), "4-byte UTF-8");
        assertEquals("quote \" & 'apos'", ApiQuestionSource.percentDecode("quote%20%22%20%26%20%27apos%27"));
    }

    @Test
    void badPercentEscapesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ApiQuestionSource.percentDecode("%zz"));
        assertThrows(IllegalArgumentException.class, () -> ApiQuestionSource.percentDecode("abc%4"));
        assertThrows(IllegalArgumentException.class, () -> ApiQuestionSource.percentDecode("%C3"), "invalid UTF-8");
    }

    @Test
    void pipesAndLineBreaksAreReplaced() throws IOException {
        Question q3 = offlineSource(1).parse(SAMPLE).get(2);
        assertEquals("Pick A/B or C d", q3.text());
        assertEquals("A/B", correctText(q3));
        assertEquals(Set.of("A/B", "x y", "p//q", "r s"), Set.copyOf(q3.options()));
    }

    @Test
    void everyQuestionEncodesToAValidQuestionFrame() throws IOException {
        for (Question q : offlineSource(2).parse(SAMPLE)) {
            Message m = new Message("QUESTION", q.id(), q.text(), q.options().get(0), q.options().get(1),
                    q.options().get(2), q.options().get(3), String.valueOf(q.timeLimitSec()));
            String wire = m.encode();
            assertEquals(1, wire.chars().filter(c -> c == '\n').count(), "one LF only: " + wire);
            assertFalse(wire.contains("\r"), wire);
            Message back = Message.decode(wire);
            assertEquals("QUESTION", back.getType());
            assertEquals(7, back.getFields().length, "id, text, A-D, seconds: " + wire);
            assertEquals(q.text(), back.getFields()[1]);
        }
    }

    // ── Answer shuffling ─────────────────────────────────────────────────

    @Test
    void correctIndexAlwaysPointsAtTheCorrectAnswer() throws IOException {
        for (long seed = 0; seed < 50; seed++) {
            List<Question> qs = offlineSource(seed).parse(SAMPLE);
            assertEquals("2", correctText(qs.get(0)));
            assertEquals("Pikachu", correctText(qs.get(1)));
            assertEquals("A/B", correctText(qs.get(2)));
        }
    }

    @Test
    void correctAnswerLandsInEveryPosition() throws IOException {
        Set<Integer> positions = new HashSet<>();
        for (long seed = 0; seed < 50; seed++) {
            positions.add(offlineSource(seed).parse(SAMPLE).get(1).correctIndex());
        }
        assertEquals(Set.of(0, 1, 2, 3), positions, "the correct answer must not always be in the same slot");
    }

    @Test
    void sameSeedGivesSameShuffle() throws IOException {
        assertEquals(offlineSource(9).parse(SAMPLE), offlineSource(9).parse(SAMPLE));
    }

    // ── Ids ──────────────────────────────────────────────────────────────

    @Test
    void idsNeverRepeatAcrossLoads() throws IOException {
        ApiQuestionSource src = offlineSource(1);
        List<String> ids = new ArrayList<>();
        for (int game = 0; game < 3; game++) {
            src.parse(SAMPLE).forEach(q -> ids.add(q.id()));
        }
        assertEquals(List.of("api1", "api2", "api3", "api4", "api5", "api6", "api7", "api8", "api9"), ids);
    }

    // ── Bad replies ──────────────────────────────────────────────────────

    @Test
    void nonzeroResponseCodeIsAnError() {
        IOException e = assertThrows(IOException.class,
                () -> offlineSource(1).parse("{\"response_code\":5,\"results\":[]}"));
        assertTrue(e.getMessage().contains("response_code 5"), e.getMessage());
        assertTrue(e.getMessage().contains("rate limit"), e.getMessage());
    }

    @Test
    void malformedJsonIsAnError() {
        for (String body : List.of("not json", "{\"response_code\":0,\"results\":[", "[1,2]", "",
                                   "{\"results\":[]}", "{\"response_code\":0}",
                                   "{\"response_code\":\"zero\",\"results\":[]}")) {
            IOException e = assertThrows(IOException.class, () -> offlineSource(1).parse(body), body);
            assertTrue(e.getMessage().startsWith("malformed JSON"), body + " → " + e.getMessage());
        }
    }

    @Test
    void emptyResultIsAnError() {
        IOException e = assertThrows(IOException.class,
                () -> offlineSource(1).parse("{\"response_code\":0,\"results\":[]}"));
        assertTrue(e.getMessage().contains("no usable questions"), e.getMessage());
    }

    @Test
    void badItemsAreSkippedButGoodOnesKept() throws IOException {
        String body = """
            {"response_code":0,"results":[
              {"type":"multiple","difficulty":"easy","question":"Q1","correct_answer":"a","incorrect_answers":["b","c"]},
              {"type":"boolean","difficulty":"easy","question":"Q2","correct_answer":"True","incorrect_answers":["False","x","y"]},
              {"type":"multiple","difficulty":"easy","question":"%20%0A","correct_answer":"a","incorrect_answers":["b","c","d"]},
              {"type":"multiple","difficulty":"easy","question":42,"correct_answer":"a","incorrect_answers":["b","c","d"]},
              {"type":"multiple","difficulty":"hard","question":"Good","correct_answer":"a","incorrect_answers":["b","c","d"]}
            ]}""";
        List<Question> qs = offlineSource(1).parse(body);
        assertEquals(1, qs.size());
        assertEquals("Good", qs.get(0).text());
    }

    @Test
    void allItemsBadIsAnError() {
        String body = "{\"response_code\":0,\"results\":[{\"question\":\"Q\"}]}";
        assertThrows(IOException.class, () -> offlineSource(1).parse(body));
    }

    // ── Over HTTP (local test server only) ───────────────────────────────

    @Test
    void loadsOverHttpFromLocalServer() throws IOException {
        http = new TestHttpServer(TestHttpServer.Reply.ok(SAMPLE));
        List<Question> qs = source(http.url(), new Random(1), new AtomicLong(), new ArrayList<>(), 2_000).load();
        assertEquals(3, qs.size());
        assertEquals(1, http.requests.get());
    }

    @Test
    void badHttpStatusIsAnError() throws IOException {
        http = new TestHttpServer(TestHttpServer.Reply.status(503));
        IOException e = assertThrows(IOException.class,
                () -> source(http.url(), new Random(), new AtomicLong(), new ArrayList<>(), 2_000).load());
        assertTrue(e.getMessage().contains("HTTP status 503"), e.getMessage());
    }

    @Test
    void readTimeoutIsAnError() throws IOException {
        http = new TestHttpServer(TestHttpServer.Reply.slow(SAMPLE, 3_000));
        ApiQuestionSource src = source(http.url(), new Random(), new AtomicLong(), new ArrayList<>(), 300);
        long t0 = System.nanoTime();
        IOException e = assertThrows(IOException.class, src::load);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
        assertTrue(ms < 2_500, "should give up after the 300 ms read timeout, took " + ms + " ms");
    }

    @Test
    void connectionRefusedIsAnError() throws IOException {
        ApiQuestionSource src = source(TestHttpServer.refusedUrl(), new Random(), new AtomicLong(), new ArrayList<>(), 1_000);
        assertThrows(IOException.class, src::load);
    }

    @Test
    void productionTimeoutsAreFiveSeconds() {
        assertEquals(5_000, ApiQuestionSource.TIMEOUT_MS);
        assertEquals(5_000L, ApiQuestionSource.MIN_REQUEST_GAP_MS);
        // Changed with the IT-only request: category=18 added, the other parameters unchanged.
        assertEquals("https://opentdb.com/api.php?amount=10&category=18&type=multiple&encode=url3986",
                ApiQuestionSource.DEFAULT_URL);
    }

    // ── Rate limit: ≥ 5 s between request starts ─────────────────────────

    @Test
    void waitsFiveSecondsFromThePreviousRequest() throws IOException {
        http = new TestHttpServer(TestHttpServer.Reply.ok(SAMPLE));
        AtomicLong clock = new AtomicLong(100_000);
        List<Long> sleeps = new ArrayList<>();
        ApiQuestionSource src = source(http.url(), new Random(), clock, sleeps, 2_000);

        src.load();                                 // first request: no wait
        assertEquals(List.of(), sleeps);

        clock.addAndGet(1_500);                     // 1.5 s later
        src.load();
        assertEquals(List.of(3_500L), sleeps, "waits the remaining 3.5 s");

        clock.addAndGet(60_000);                    // a long game later
        src.load();
        assertEquals(List.of(3_500L), sleeps, "no wait when 5 s have already passed");
        assertEquals(3, http.requests.get(), "one HTTP request per load, no retries");
    }

    @Test
    void failedRequestStillCountsForTheRateLimit() throws IOException {
        http = new TestHttpServer(TestHttpServer.Reply.status(500));
        AtomicLong clock = new AtomicLong(0);
        List<Long> sleeps = new ArrayList<>();
        ApiQuestionSource src = source(http.url(), new Random(), clock, sleeps, 2_000);
        assertThrows(IOException.class, src::load);
        assertEquals(1, http.requests.get(), "no retry after a failure");
        http.setReply(TestHttpServer.Reply.ok(SAMPLE));
        src.load();
        assertEquals(List.of(5_000L), sleeps);
    }

    @Test
    void interruptDuringRateLimitWaitAbortsTheLoad() throws IOException {
        http = new TestHttpServer(TestHttpServer.Reply.ok(SAMPLE));
        ApiQuestionSource src = new ApiQuestionSource(http.url(), new Random(), () -> 0L,
                ms -> { throw new InterruptedException(); }, 2_000);
        src.load();
        assertThrows(InterruptedIOException.class, src::load);
        assertTrue(Thread.interrupted(), "interrupt flag restored (and cleared here)");
        assertEquals(1, http.requests.get());
    }

    // ── cancel(): server shutdown during a request ──────────────────────

    @Test
    void cancelAbortsAnInFlightRequest() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        http = new TestHttpServer(TestHttpServer.Reply.blockUntil(never));
        ApiQuestionSource src = source(http.url(), new Random(), new AtomicLong(), new ArrayList<>(), 10_000);

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread loader = new Thread(() -> {
            try { src.load(); } catch (Throwable t) { thrown.set(t); }
        });
        loader.start();
        assertTrue(http.requestArrived.await(5, TimeUnit.SECONDS));

        long t0 = System.nanoTime();
        src.cancel();
        loader.join(5_000);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        never.countDown();

        assertFalse(loader.isAlive());
        assertInstanceOf(InterruptedIOException.class, thrown.get());
        assertTrue(ms < 3_000, "cancel should not wait for the 10 s read timeout, took " + ms + " ms");
    }
}
