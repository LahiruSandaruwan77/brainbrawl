package quiz.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class MessageTest {
    @ParameterizedTest
    @MethodSource("wireMessages")
    void encodesAndDecodesWireMessages(String wireLine, String type, String[] fields) {
        String encoded = new Message(type, fields).encode();
        assertEquals(wireLine + "\n", encoded);
        assertDecoded(wireLine, type, fields);
        assertDecoded(encoded, type, fields);
        assertDecoded(wireLine + "\r\n", type, fields);
    }

    static Stream<Arguments> wireMessages() {
        return Stream.of(
                Arguments.of("JOIN|Alice", Protocol.JOIN, new String[]{"Alice"}),
                Arguments.of("WELCOME|Alice", Protocol.WELCOME, new String[]{"Alice"}),
                Arguments.of("QUESTION|q1|Capital of Japan?|Tokyo|Kyoto|Osaka|Nara|15",
                        Protocol.QUESTION,
                        new String[]{"q1", "Capital of Japan?", "Tokyo", "Kyoto", "Osaka", "Nara", "15"}),
                Arguments.of("ANSWER|q1|A", Protocol.ANSWER, new String[]{"q1", "A"}),
                Arguments.of("RESULT|q1|A", Protocol.RESULT, new String[]{"q1", "A"}),
                Arguments.of("SCORES|Alice:100,Bob:50", Protocol.SCORES,
                        new String[]{"Alice:100,Bob:50"}),
                Arguments.of("END|Alice", Protocol.END, new String[]{"Alice"}),
                Arguments.of("ERROR|name taken", Protocol.ERROR, new String[]{"name taken"})
        );
    }

    @Test
    void preservesEmptyFieldsAndWhitespace() {
        String[] fields = {"", "  a field\t ", "", ""};
        String encoded = new Message("CUSTOM", fields).encode();
        assertEquals("CUSTOM||  a field\t ||\n", encoded);
        assertDecoded(encoded, "CUSTOM", fields);
    }

    @Test
    void distinguishesNoFieldsFromAnEmptyField() {
        assertEquals("JOIN\n", new Message(Protocol.JOIN).encode());
        assertEquals("JOIN|\n", new Message(Protocol.JOIN, "").encode());
        assertDecoded("JOIN\n", Protocol.JOIN);
        assertDecoded("JOIN|\n", Protocol.JOIN, "");
    }

    @Test
    void preservesUnicodeText() {
        String name = "José 東京 🎯";
        String encoded = new Message(Protocol.JOIN, name).encode();
        assertEquals("JOIN|José 東京 🎯\n", encoded);
        assertDecoded(encoded, Protocol.JOIN, name);
    }

    @Test
    void acceptsLegacyNullFieldArray() {
        assertEquals("JOIN\n", new Message(Protocol.JOIN, (String[]) null).encode());
    }

    private static void assertDecoded(String line, String type, String... fields) {
        Message decoded = Message.decode(line);
        assertEquals(type, decoded.getType());
        assertArrayEquals(fields, decoded.getFields());
    }
}
