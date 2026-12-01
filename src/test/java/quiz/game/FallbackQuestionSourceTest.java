package quiz.game;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every way the API can fail must end in the local question set.
 * The "API" is {@link TestHttpServer} on 127.0.0.1, never the internet.
 */
@Timeout(20)
class FallbackQuestionSourceTest {

    private static final List<Question> FILE_SET =
            List.of(new Question("q01", "From the file?", List.of("a", "b", "c", "d"), 0, 10));

    /** Stand-in for the local file: counts loads and returns FILE_SET. */
    static final class FakeSource implements QuestionSource {
        final AtomicInteger loads = new AtomicInteger();
        final List<Question> result;
        final IOException failure;
        FakeSource(List<Question> result) { this.result = result; this.failure = null; }
        FakeSource(IOException failure) { this.result = null; this.failure = failure; }
        @Override public List<Question> load() throws IOException {
            loads.incrementAndGet();
            if (failure != null) throw failure;
            return result;
        }
        @Override public String describe() { return "fake"; }
    }

    private TestHttpServer http;

    @AfterEach
    void stopHttp() {
        if (http != null) http.close();
    }

    private static ApiQuestionSource api(String url) {
        return new ApiQuestionSource(url, new Random(1), System::currentTimeMillis, ms -> { }, 300);
    }

    private List<Question> loadWithApiReply(TestHttpServer.Reply reply, FakeSource file) throws IOException {
        http = new TestHttpServer(reply);
        return new FallbackQuestionSource(api(http.url()), file).load();
    }

    @Test
    void workingApiIsUsedAndFileIsNotRead() throws IOException {
        FakeSource file = new FakeSource(FILE_SET);
        List<Question> qs = loadWithApiReply(TestHttpServer.Reply.ok(TestHttpServer.sampleJson()), file);
        assertEquals(3, qs.size());
        assertTrue(qs.get(0).id().startsWith("api"));
        assertEquals(0, file.loads.get());
    }

    @Test
    void networkErrorFallsBackToFile() throws IOException {
        FakeSource file = new FakeSource(FILE_SET);
        assertEquals(FILE_SET, new FallbackQuestionSource(api(TestHttpServer.refusedUrl()), file).load());
        assertEquals(1, file.loads.get());
    }

    @Test
    void timeoutFallsBackToFile() throws IOException {
        FakeSource file = new FakeSource(FILE_SET);
        assertEquals(FILE_SET, loadWithApiReply(TestHttpServer.Reply.slow(TestHttpServer.sampleJson(), 3_000), file));
    }

    @Test
    void badHttpStatusFallsBackToFile() throws IOException {
        assertEquals(FILE_SET, loadWithApiReply(TestHttpServer.Reply.status(500), new FakeSource(FILE_SET)));
    }

    @Test
    void nonzeroResponseCodeFallsBackToFile() throws IOException {
        assertEquals(FILE_SET, loadWithApiReply(
                TestHttpServer.Reply.ok("{\"response_code\":5,\"results\":[]}"), new FakeSource(FILE_SET)));
    }

    @Test
    void malformedJsonFallsBackToFile() throws IOException {
        assertEquals(FILE_SET, loadWithApiReply(
                TestHttpServer.Reply.ok("<html>oops</html>"), new FakeSource(FILE_SET)));
    }

    @Test
    void emptyResultFallsBackToFile() throws IOException {
        assertEquals(FILE_SET, loadWithApiReply(
                TestHttpServer.Reply.ok("{\"response_code\":0,\"results\":[]}"), new FakeSource(FILE_SET)));
    }

    @Test
    void unexpectedRuntimeErrorFallsBackToFile() throws IOException {
        QuestionSource broken = new QuestionSource() {
            @Override public List<Question> load() { throw new IllegalStateException("bug"); }
            @Override public String describe() { return "broken"; }
        };
        assertEquals(FILE_SET, new FallbackQuestionSource(broken, new FakeSource(FILE_SET)).load());
    }

    @Test
    void bothFailingGivesOneErrorWithBothReasons() throws IOException {
        http = new TestHttpServer(TestHttpServer.Reply.status(503));
        FakeSource file = new FakeSource(new IOException("disk on fire"));
        IOException e = assertThrows(IOException.class,
                () -> new FallbackQuestionSource(api(http.url()), file).load());
        assertTrue(e.getMessage().contains("HTTP status 503"), e.getMessage());
        assertTrue(e.getMessage().contains("disk on fire"), e.getMessage());
    }

    @Test
    void interruptIsNotTreatedAsAFailure() {
        QuestionSource interrupted = new QuestionSource() {
            @Override public List<Question> load() throws IOException { throw new InterruptedIOException("stop"); }
            @Override public String describe() { return "stopping"; }
        };
        FakeSource file = new FakeSource(FILE_SET);
        assertThrows(InterruptedIOException.class, () -> new FallbackQuestionSource(interrupted, file).load());
        assertEquals(0, file.loads.get(), "no fallback while shutting down");
    }
}
