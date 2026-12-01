package quiz.common;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ProtocolTest {
    private final ByteBuffer buffer = ByteBuffer.allocate(4096);

    @Test
    void readsOneCompleteMessage() {
        assertEquals(List.of("JOIN|Alice"), appendAndRead("JOIN|Alice\n"));
    }

    @Test
    void readsMessageSplitAcrossTwoReads() {
        assertEquals(List.of(), appendAndRead("JO"));
        assertEquals(List.of("JOIN|Alice"), appendAndRead("IN|Alice\n"));
    }

    @Test
    void readsMessageSplitAcrossSeveralReads() {
        assertEquals(List.of(), appendAndRead("ANSWER"));
        assertEquals(List.of(), appendAndRead("|q1"));
        assertEquals(List.of(), appendAndRead("|A"));
        assertEquals(List.of("ANSWER|q1|A"), appendAndRead("\n"));
    }

    @Test
    void readsMultipleMessagesInOrder() {
        assertEquals(List.of("JOIN|Alice", "ANSWER|q1|A", "END|Alice"),
                appendAndRead("JOIN|Alice\nANSWER|q1|A\nEND|Alice\n"));
    }

    @Test
    void keepsPartialMessageAfterCompleteMessage() {
        assertEquals(List.of("JOIN|Alice"), appendAndRead("JOIN|Alice\nANS"));
        assertEquals(List.of("ANSWER|q1|A"), appendAndRead("WER|q1|A\n"));
    }

    @Test
    void removesOnlyTheCrImmediatelyBeforeLf() {
        assertEquals(List.of("JOIN|Alice", "CUSTOM|a\rb\r"),
                appendAndRead("JOIN|Alice\r\nCUSTOM|a\rb\r\r\n"));
    }

    @Test
    void readsCrLfSplitAcrossReads() {
        assertEquals(List.of(), appendAndRead("JOIN|Alice\r"));
        assertEquals(List.of("JOIN|Alice"), appendAndRead("\n"));
    }

    @Test
    void preservesUtf8CharacterSplitAcrossReads() {
        byte[] message = "JOIN|José\n".getBytes(StandardCharsets.UTF_8);
        int split = message.length - 2; // Between the two UTF-8 bytes of é.
        buffer.put(message, 0, split);
        assertEquals(List.of(), Protocol.readFrames(buffer));
        buffer.put(message, split, message.length - split);
        assertEquals(List.of("JOIN|José"), Protocol.readFrames(buffer));
    }

    @Test
    void readsEmptyBuffer() {
        assertEquals(List.of(), Protocol.readFrames(buffer));
        assertEquals(0, buffer.position());
        assertEquals(buffer.capacity(), buffer.limit());
    }

    @Test
    void returnsEmptyFrame() {
        assertEquals(List.of("", ""), appendAndRead("\n\r\n"));
    }

    @Test
    void acceptsLfAtExactServerBoundary() {
        String line = "é".repeat(2047) + "x";
        assertEquals(List.of(line), appendAndRead(line + "\n"));
        assertEquals(0, buffer.position());
        assertEquals(buffer.capacity(), buffer.remaining());
    }

    @Test
    void retainsFullUnfinishedFrameAndExposesThatBufferIsFull() {
        String unfinished = "x".repeat(4095) + "y";
        assertEquals(List.of(), appendAndRead(unfinished));
        assertFalse(buffer.hasRemaining());
        assertEquals(4096, buffer.position());
        assertEquals(4096, buffer.limit());
        ByteBuffer retained = buffer.duplicate();
        retained.flip();
        assertEquals(unfinished, StandardCharsets.UTF_8.decode(retained).toString());
    }

    @Test
    void compactsTailAndRestoresWritePositionAndLimit() {
        assertEquals(List.of("JOIN|Alice"), appendAndRead("JOIN|Alice\nANS"));
        assertEquals(3, buffer.position());
        assertEquals(buffer.capacity(), buffer.limit());
        assertEquals(buffer.capacity() - 3, buffer.remaining());
        assertEquals((byte) 'A', buffer.get(0));
        assertEquals((byte) 'N', buffer.get(1));
        assertEquals((byte) 'S', buffer.get(2));
    }

    private List<String> appendAndRead(String text) {
        buffer.put(text.getBytes(StandardCharsets.UTF_8));
        return Protocol.readFrames(buffer);
    }
}
