package quiz.game;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the bundled IT question bank (src/main/resources/questions.txt) so
 * edits to the file cannot silently break games or the client layout.
 * Fact-checking the answers is a human job; this checks the shape.
 */
class BundledQuestionsTest {

    private static final Path FILE = FileQuestionSource.PROJECT_FILE;
    static final int MAX_TEXT = 70, MAX_OPTION = 30;

    private static List<Question> load() throws IOException {
        return QuestionLoader.load(FILE);
    }

    @Test
    void atLeastFortyQuestions() throws IOException {
        assertTrue(load().size() >= 40, "got " + load().size());
    }

    @Test
    void idsAreUnique() throws IOException {
        List<String> ids = load().stream().map(Question::id).toList();
        assertEquals(ids.size(), Set.copyOf(ids).size(), "duplicate ids in " + ids);
    }

    @Test
    void fourDistinctOptionsSoExactlyOneIsCorrect() throws IOException {
        for (Question q : load()) {
            Set<String> lower = q.options().stream().map(String::toLowerCase).collect(Collectors.toSet());
            assertEquals(4, lower.size(), q.id() + " has repeated options " + q.options());
        }
    }

    @Test
    void textsAreShortEnoughForTheClient() throws IOException {
        for (Question q : load()) {
            assertTrue(q.text().length() <= MAX_TEXT, q.id() + " text is " + q.text().length() + " chars");
            for (String o : q.options()) {
                assertTrue(o.length() <= MAX_OPTION, q.id() + " option \"" + o + "\" is too long");
            }
        }
    }

    @Test
    void correctAnswersAreSpreadOverAllPositions() throws IOException {
        List<Question> qs = load();
        Map<Integer, Long> perPosition = qs.stream()
                .collect(Collectors.groupingBy(Question::correctIndex, Collectors.counting()));
        assertEquals(Set.of(0, 1, 2, 3), perPosition.keySet(), "positions used: " + perPosition);
        for (long n : perPosition.values()) {
            assertTrue(n >= qs.size() / 6, "positions are unbalanced: " + perPosition);
        }
    }

    @Test
    void noPipesOrControlCharactersInsideFields() throws IOException {
        // QuestionLoader splits on '|', so a pipe would show up as a wrong field
        // count; this also checks each data line has exactly 7 separators.
        for (String line : Files.readAllLines(FILE, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            assertEquals(7, line.chars().filter(c -> c == '|').count(), line);
            assertTrue(line.chars().noneMatch(c -> Character.isISOControl(c) && c != '\t'), line);
        }
    }

    @Test
    void timeLimitsAreBetweenTenAndFifteenSeconds() throws IOException {
        for (Question q : load()) {
            assertTrue(q.timeLimitSec() >= 10 && q.timeLimitSec() <= 15, q.id());
        }
    }

    @Test
    void coversEveryRequiredTopicGroup() throws IOException {
        Map<String, Question> byId = load().stream().collect(Collectors.toMap(Question::id, Function.identity()));
        // A loose keyword check per topic, so a rewrite cannot drop one completely.
        Set<String> found = new HashSet<>();
        for (Question q : byId.values()) {
            String t = (q.text() + " " + String.join(" ", q.options())).toLowerCase();
            if (t.contains("tcp")) found.add("tcp");
            if (t.contains("udp")) found.add("udp");
            if (t.contains("ipv4") || t.contains("ipv6")) found.add("ip");
            if (t.contains("socket")) found.add("sockets");
            if (t.contains("nio") || t.contains("selector") || t.contains("bytebuffer")) found.add("nio");
            if (t.contains("java")) found.add("programming");
            if (t.contains("sql")) found.add("databases");
            if (t.contains("linux") || t.contains("process")) found.add("os");
            if (t.contains("byte") || t.contains("cpu") || t.contains("memory")) found.add("hardware");
        }
        assertEquals(Set.of("tcp", "udp", "ip", "sockets", "nio", "programming", "databases", "os", "hardware"), found);
    }
}
