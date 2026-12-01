package quiz.game;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Owner: Member 3.
 * Questions from the local pipe-delimited file, parsed by {@link QuestionLoader}.
 * Every {@link #load()} re-reads the file and returns {@value #QUESTIONS_PER_GAME}
 * questions chosen at random, in random order (all of them, shuffled, if the
 * file has fewer). The same rule applies to the default file and to a file given
 * on the command line.
 *
 * <p>Two ways to pick the file:
 * <ul>
 *   <li>{@link #FileQuestionSource(Path, Random)}: exactly that file.</li>
 *   <li>{@link #defaultLookup(Random)}: {@code src/main/resources/questions.txt}
 *       (running from the project root), then {@code questions.txt} on the
 *       classpath (e.g. inside a jar).</li>
 * </ul>
 */
public final class FileQuestionSource implements QuestionSource {

    /** Questions per game: a random choice of this many, or all of them if the file has fewer. */
    public static final int QUESTIONS_PER_GAME = 10;

    /** Relative project path tried first by {@link #defaultLookup(Random)}. */
    static final Path PROJECT_FILE = Path.of("src", "main", "resources", "questions.txt");

    /** Classpath resource tried second by {@link #defaultLookup(Random)}. */
    static final String CLASSPATH_RESOURCE = "/questions.txt";

    private final Path file;          // null = default lookup
    private final Random random;

    /** Classpath copy, made once per source (the resource cannot change at run time). */
    private Path classpathCopy;

    /** Use exactly {@code file}; a missing or bad file is an error, not a fallback. */
    public FileQuestionSource(Path file, Random random) {
        this.file = file;
        this.random = random;
    }

    private FileQuestionSource(Random random) {
        this(null, random);
    }

    /** The project file, then the classpath resource. */
    public static FileQuestionSource defaultLookup(Random random) {
        return new FileQuestionSource(random);
    }

    @Override
    public synchronized List<Question> load() throws IOException {
        Path path = resolve();
        List<Question> questions;
        try {
            questions = QuestionLoader.load(path);
        } catch (IllegalArgumentException e) {
            throw new IOException("bad question file " + path + ": " + e.getMessage(), e);
        }
        if (questions.isEmpty()) {
            throw new IOException("question file " + path + " has no questions");
        }
        // Shuffle, then keep the first QUESTIONS_PER_GAME: a random choice in random order.
        List<Question> shuffled = new ArrayList<>(questions);
        Collections.shuffle(shuffled, random);
        return List.copyOf(shuffled.subList(0, Math.min(QUESTIONS_PER_GAME, shuffled.size())));
    }

    @Override
    public String describe() {
        return file != null ? "file " + file : "local question file";
    }

    private Path resolve() throws IOException {
        if (file != null) return file;
        if (Files.isRegularFile(PROJECT_FILE)) return PROJECT_FILE;
        if (classpathCopy == null) {
            // QuestionLoader needs a Path; a classpath resource may be inside a
            // jar, so copy it to a temp file first.
            try (InputStream in = FileQuestionSource.class.getResourceAsStream(CLASSPATH_RESOURCE)) {
                if (in == null) {
                    throw new IOException("questions.txt not found in " + PROJECT_FILE
                            + " or on the classpath (give a file path argument)");
                }
                Path tmp = Files.createTempFile("brainbrawl-questions", ".txt");
                tmp.toFile().deleteOnExit();
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                classpathCopy = tmp;
            }
        }
        return classpathCopy;
    }
}
