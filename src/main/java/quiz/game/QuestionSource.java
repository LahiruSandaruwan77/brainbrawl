package quiz.game;

import java.io.IOException;
import java.util.List;

/**
 * Owner: Member 3.
 * Where the questions for one game come from. The server asks for a fresh set
 * before every game, so each call to {@link #load()} may return different
 * questions (a new API batch, or the file in a new order).
 *
 * <p>Implementations:
 * <ul>
 *   <li>{@link ApiQuestionSource}: Open Trivia Database over HTTP</li>
 *   <li>{@link FileQuestionSource}: the local pipe-delimited file</li>
 *   <li>{@link FallbackQuestionSource}: try one source, use another on failure</li>
 * </ul>
 *
 * <p>{@link #load()} may block (network, disk). The server therefore calls it
 * on a background thread, never on the Selector thread.
 */
public interface QuestionSource {

    /**
     * Load one game's worth of questions.
     *
     * @return a non-empty list of valid questions
     * @throws java.io.InterruptedIOException if the calling thread was interrupted
     *         (the server is shutting down)
     * @throws IOException if no questions could be loaded; the message says why
     */
    List<Question> load() throws IOException;

    /** Short human-readable name for log lines, e.g. "Open Trivia Database". */
    String describe();

    /**
     * Abort a {@link #load()} that is blocked in I/O on another thread, so the
     * loader thread can stop quickly at shutdown. Thread-safe. After this,
     * further loads may fail. Default: nothing to abort.
     */
    default void cancel() { }
}
