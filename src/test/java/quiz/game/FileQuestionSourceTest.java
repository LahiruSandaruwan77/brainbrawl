package quiz.game;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link FileQuestionSource}: reuse of QuestionLoader plus shuffling. */
class FileQuestionSourceTest {

    @TempDir Path dir;

    private Path writeQuestions(int count) throws IOException {
        StringBuilder sb = new StringBuilder("# test file\n");
        for (int i = 1; i <= count; i++) {
            sb.append("q").append(i).append("|Question ").append(i).append("?|A|B|C|D|1|10\n");
        }
        Path f = dir.resolve("q.txt");
        Files.writeString(f, sb.toString());
        return f;
    }

    private static List<String> ids(List<Question> qs) {
        return qs.stream().map(Question::id).toList();
    }

    @Test
    void loadsEveryQuestionFromTheFile() throws IOException {
        Path f = writeQuestions(10);
        List<Question> qs = new FileQuestionSource(f, new Random(1)).load();
        assertEquals(10, qs.size());
        Set<String> expected = QuestionLoader.load(f).stream().map(Question::id).collect(Collectors.toSet());
        assertEquals(expected, Set.copyOf(ids(qs)), "same questions, only reordered");
    }

    @Test
    void eachLoadShufflesTheOrder() throws IOException {
        Path f = writeQuestions(10);
        FileQuestionSource src = new FileQuestionSource(f, new Random(42));
        List<String> fileOrder = ids(QuestionLoader.load(f));
        List<String> first = ids(src.load());
        List<String> second = ids(src.load());
        assertNotEquals(fileOrder, first, "order should be shuffled");
        assertNotEquals(first, second, "two games should not get the same order");
    }

    @Test
    void sameSeedGivesSameOrder() throws IOException {
        Path f = writeQuestions(10);
        assertEquals(ids(new FileQuestionSource(f, new Random(7)).load()),
                     ids(new FileQuestionSource(f, new Random(7)).load()));
    }

    @Test
    void missingFileIsAnIOException() {
        FileQuestionSource src = new FileQuestionSource(dir.resolve("nope.txt"), new Random());
        assertThrows(IOException.class, src::load);
    }

    @Test
    void malformedFileIsAnIOExceptionWithTheLineNumber() throws IOException {
        Path f = dir.resolve("bad.txt");
        Files.writeString(f, "q1|ok?|A|B|C|D|1|10\nbroken|line\n");
        IOException e = assertThrows(IOException.class, () -> new FileQuestionSource(f, new Random()).load());
        assertTrue(e.getMessage().contains("Line 2"), e.getMessage());
    }

    @Test
    void fileWithNoQuestionsIsAnError() throws IOException {
        Path f = dir.resolve("empty.txt");
        Files.writeString(f, "# only a comment\n\n");
        assertThrows(IOException.class, () -> new FileQuestionSource(f, new Random()).load());
    }

    @Test
    void defaultLookupFindsTheBundledQuestionFile() throws IOException {
        // Maven runs tests from the project root, so this is src/main/resources/questions.txt.
        List<Question> qs = FileQuestionSource.defaultLookup(new Random(3)).load();
        assertFalse(qs.isEmpty());
    }
}
