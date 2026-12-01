package quiz.common;

import java.util.Arrays;
import java.util.regex.Pattern;

/** Owner: Member 2. A parsed protocol message (type + fields). */
public class Message {
    private static final String FIELD_SEPARATOR = String.valueOf(Protocol.DELIMITER);
    private static final Pattern FIELD_SPLITTER = Pattern.compile(Pattern.quote(FIELD_SEPARATOR));

    private final String type;
    private final String[] fields;

    public Message(String type, String... fields) {
        this.type = type;
        this.fields = fields;
    }

    public String getType() { return type; }
    public String[] getFields() { return fields; }

    /** Encode this message in the unescaped wire format, followed by LF. */
    public String encode() {
        if (fields == null || fields.length == 0) {
            return type + String.valueOf(Protocol.TERMINATOR);
        }
        return type + Protocol.DELIMITER + String.join(FIELD_SEPARATOR, fields)
                + Protocol.TERMINATOR;
    }

    /** Decode one message line, optionally ending in LF or CRLF. */
    public static Message decode(String line) {
        int end = line.length();
        if (end > 0 && line.charAt(end - 1) == Protocol.TERMINATOR) {
            end--;
            if (end > 0 && line.charAt(end - 1) == '\r') {
                end--;
            }
        }
        String[] parts = FIELD_SPLITTER.split(line.substring(0, end), -1);
        return new Message(parts[0], Arrays.copyOfRange(parts, 1, parts.length));
    }
}
