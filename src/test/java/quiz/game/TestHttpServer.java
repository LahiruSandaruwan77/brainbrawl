package quiz.game;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A tiny local HTTP server (JDK's com.sun.net.httpserver) standing in for the
 * Open Trivia Database, so tests never touch the real internet.
 */
final class TestHttpServer implements AutoCloseable {

    /** How the fake API should answer. */
    record Reply(int status, String body, long delayMs, CountDownLatch block) {
        static Reply ok(String body)            { return new Reply(200, body, 0, null); }
        static Reply status(int status)         { return new Reply(status, "{}", 0, null); }
        static Reply slow(String body, long ms) { return new Reply(200, body, ms, null); }
        /** Hold the request open until {@code latch} opens (or 30 s). */
        static Reply blockUntil(CountDownLatch latch) { return new Reply(200, "{}", 0, latch); }
    }

    private final HttpServer server;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "test-http");
        t.setDaemon(true);
        return t;
    });
    private volatile Reply reply;
    final AtomicInteger requests = new AtomicInteger();
    /** Counts down when a request arrives (for tests that act mid-request). */
    final CountDownLatch requestArrived = new CountDownLatch(1);

    TestHttpServer(Reply reply) throws IOException {
        this.reply = reply;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(pool);
        server.createContext("/api.php", exchange -> {
            requests.incrementAndGet();
            requestArrived.countDown();
            Reply r = this.reply;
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
        });
        server.start();
    }

    void setReply(Reply reply) { this.reply = reply; }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort()
                + "/api.php?amount=10&type=multiple&encode=url3986";
    }

    /** A URL on a local port with nothing listening: connection refused. */
    static String refusedUrl() throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        return "http://127.0.0.1:" + port + "/api.php";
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
