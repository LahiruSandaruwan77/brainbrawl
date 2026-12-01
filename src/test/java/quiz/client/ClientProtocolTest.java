package quiz.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@Timeout(20)
class ClientProtocolTest {
    @Test
    void exchangesFramedMessagesAndDispatchesGuiCallbacks() throws Exception {
        BlockingQueue<List<String>> callbacks = new LinkedBlockingQueue<>();
        BlockingQueue<Thread> readers = new LinkedBlockingQueue<>();
        ClientMessageHandler handler = new ClientMessageHandler(
                parts -> callbacks.add(List.of(parts)),
                parts -> callbacks.add(List.of(parts)),
                parts -> callbacks.add(List.of(parts)),
                parts -> callbacks.add(List.of(parts)),
                parts -> callbacks.add(List.of(parts)),
                error -> callbacks.add(List.of("error callback", error)));

        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket listener = new ServerSocket(0, 1, loopback);
             ClientConnection client = new ClientConnection(handler::handle,
                     reason -> readers.add(Thread.currentThread()))) {
            listener.setSoTimeout(5_000);
            client.connect(loopback.getHostAddress(), listener.getLocalPort());
            try (Socket peer = listener.accept()) {
                peer.setSoTimeout(5_000);
                InputStream incoming = peer.getInputStream();
                OutputStream outgoing = peer.getOutputStream();

                client.send("JOIN|Jos\u00e9");
                assertWireBytes("JOIN|Jos\u00e9\n", incoming);

                write(outgoing, "WELCOME|Jos\u00e9\r\nQUES");
                assertCallback(callbacks, "WELCOME", "Jos\u00e9");
                write(outgoing, "TION|q1|2 + 2 = ?|3|4|5|6|10\n");
                assertCallback(callbacks, "QUESTION", "q1", "2 + 2 = ?", "3", "4", "5", "6", "10");

                client.send("ANSWER|q1|B");
                assertWireBytes("ANSWER|q1|B\n", incoming);

                write(outgoing, "RESULT|q1|B\nSCORES|Jos\u00e9:100,bob:0\nEND|Jos\u00e9\n"
                        + "ERROR|name taken\nFUTURE|value\nRESULT|q1\n");
                assertCallback(callbacks, "RESULT", "q1", "B");
                assertCallback(callbacks, "SCORES", "Jos\u00e9:100,bob:0");
                assertCallback(callbacks, "END", "Jos\u00e9");
                assertCallback(callbacks, "error callback", "name taken");
                assertCallback(callbacks, "error callback", "Unknown message: FUTURE|value");
                assertCallback(callbacks, "error callback", "Invalid message format: RESULT");

                peer.shutdownOutput();
                assertEquals(-1, incoming.read(), "no extra bytes after the final LF");
                Thread reader = readers.poll(5, TimeUnit.SECONDS);
                assertNotNull(reader, "the client should report the peer's EOF");
                reader.join(5_000);
                assertFalse(reader.isAlive(), "the client reader should stop after EOF");
                assertEquals(List.of(), List.copyOf(callbacks));
            }
        }
    }

    private static void assertWireBytes(String expected, InputStream incoming) throws Exception {
        byte[] bytes = expected.getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(bytes, incoming.readNBytes(bytes.length));
    }

    private static void write(OutputStream outgoing, String response) throws Exception {
        outgoing.write(response.getBytes(StandardCharsets.UTF_8));
        outgoing.flush();
    }

    private static void assertCallback(BlockingQueue<List<String>> callbacks, String... expected)
            throws InterruptedException {
        assertEquals(List.of(expected), callbacks.poll(5, TimeUnit.SECONDS));
    }
}
