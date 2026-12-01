package quiz.common;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Owner: Member 2. Protocol constants and newline framing helpers. */
public final class Protocol {
    public static final int PORT = 5050;
    public static final char DELIMITER = '|';
    public static final char TERMINATOR = '\n';

    public static final String JOIN = "JOIN";
    public static final String WELCOME = "WELCOME";
    public static final String QUESTION = "QUESTION";
    public static final String ANSWER = "ANSWER";
    public static final String RESULT = "RESULT";
    public static final String SCORES = "SCORES";
    public static final String END = "END";
    public static final String ERROR = "ERROR";

    private Protocol() {}

    /**
     * Extract all complete UTF-8 lines from a buffer in write mode.
     * Returned lines exclude LF and an optional CR immediately before it.
     *
     * <p>The buffer returns to write mode with any unfinished line retained.
     * If {@link ByteBuffer#hasRemaining()} is false afterward, that line filled
     * the buffer without an LF. With the server's 4096-byte buffer, a complete
     * frame can occupy at most 4096 bytes including the line ending.
     */
    public static List<String> readFrames(ByteBuffer buffer) {
        List<String> frames = new ArrayList<>();
        buffer.flip();

        for (int index = buffer.position(); index < buffer.limit(); index++) {
            if (buffer.get(index) == (byte) TERMINATOR) {
                byte[] line = new byte[index - buffer.position()];
                buffer.get(line);
                buffer.get(); // Consume LF.

                int length = line.length;
                if (length > 0 && line[length - 1] == '\r') {
                    length--;
                }
                frames.add(new String(line, 0, length, StandardCharsets.UTF_8));
            }
        }

        buffer.compact();
        return frames;
    }
}
