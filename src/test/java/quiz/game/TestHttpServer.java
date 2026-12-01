package quiz.game;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * A tiny local HTTP server (JDK's com.sun.net.httpserver) standing in for the
 * Open Trivia Database, so tests never touch the real internet.
 *
 * <p>Serves {@code /api.php} (questions) and {@code /api_token.php} (session
 * tokens). Each endpoint answers from its script queue first, then with its
 * default reply. Every request is logged as "path?query", with the time from
 * an optional (fake) clock.
 */
final class TestHttpServer implements AutoCloseable {

    /** How the fake API should answer. */
    record Reply(int status, String body, long delayMs, CountDownLatch block) {
        static Reply ok(String body)            { return new Reply(200, body, 0, null); }
        static Reply status(int status)         { return new Reply(status, "{}", 0, null); }
        static Reply slow(String body, long ms) { return new Reply(200, body, ms, null); }
        /** Hold the request open until {@code latch} opens (or 30 s). */
        static Reply blockUntil(CountDownLatch latch) { return new Reply(200, "{}", 0, latch); }
        /** {"response_code":code,"results":[]} */
        static Reply code(int code)             { return ok("{\"response_code\":" + code + ",\"results\":[]}"); }
        /** A successful token request or reset. */
        static Reply token(String token)        { return ok("{\"response_code\":0,\"token\":\"" + token + "\"}"); }
    }

    private final HttpServer server;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "test-http");
        t.setDaemon(true);
        return t;
    });
    private volatile Reply reply;
    private volatile Reply tokenReply = Reply.token("tokDefault");
    final Queue<Reply> apiScript = new ConcurrentLinkedQueue<>();
    final Queue<Reply> tokenScript = new ConcurrentLinkedQueue<>();
    /** Question requests only (unchanged meaning for older tests). */
    final AtomicInteger requests = new AtomicInteger();
    /** Every request, as "path?query", in arrival order. */
    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    /** Clock value at each request (same order as {@link #log}). */
    final List<Long> times = Collections.synchronizedList(new ArrayList<>());
    private volatile LongSupplier clock = () -> 0L;
    /** Counts down when a request arrives (for tests that act mid-request). */
    final CountDownLatch requestArrived = new CountDownLatch(1);

    TestHttpServer(Reply reply) throws IOException {
        this.reply = reply;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(pool);
        server.createContext("/api.php", exchange -> {
            requests.incrementAndGet();
            Reply scripted = apiScript.poll();
            answer(exchange, scripted != null ? scripted : this.reply);
        });
        server.createContext("/api_token.php", exchange -> {
            Reply scripted = tokenScript.poll();
            answer(exchange, scripted != null ? scripted : this.tokenReply);
        });
        server.start();
    }

    private void answer(HttpExchange exchange, Reply r) {
        log.add(exchange.getRequestURI().toString());
        times.add(clock.getAsLong());
        requestArrived.countDown();
        try {
            if (r.delayMs() > 0) Thread.sleep(r.delayMs());
            if (r.block() != null) r.block().await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        byte[] body = r.body().getBytes(StandardCharsets.UTF_8);
        try {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(r.status(), body.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
        } catch (IOException ignored) {
            // client gave up (timeout / cancel): fine
        } finally {
            exchange.close();
        }
    }

    void setReply(Reply reply) { this.reply = reply; }
    void setTokenReply(Reply reply) { this.tokenReply = reply; }
    void setClock(LongSupplier clock) { this.clock = clock; }

    /** Base URL, like {@code https://opentdb.com}; the source adds the paths. */
    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** A base URL on a local port with nothing listening: connection refused. */
    static String refusedUrl() throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        return "http://127.0.0.1:" + port;
    }

    static String sampleJson() {
        try (InputStream in = TestHttpServer.class.getResourceAsStream("/opentdb-sample.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        pool.shutdownNow();
    }
}
