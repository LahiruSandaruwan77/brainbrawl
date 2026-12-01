package quiz.game;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;

/**
 * Owner: Member 3.
 * Try {@code primary} once; if it fails for any reason, log why and load from
 * {@code fallback}. The default server source is
 * {@code new FallbackQuestionSource(api, FileQuestionSource.defaultLookup(..))}.
 *
 * <p>An interrupt (server shutdown) is passed straight up: no fallback then.
 */
public final class FallbackQuestionSource implements QuestionSource {

    private final QuestionSource primary;
    private final QuestionSource fallback;

    public FallbackQuestionSource(QuestionSource primary, QuestionSource fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public List<Question> load() throws IOException {
        String primaryReason;
        try {
            return primary.load();
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            primaryReason = reason(e);
        }
        log(primary.describe() + " failed: " + primaryReason + " — using " + fallback.describe() + ".");
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("interrupted before loading the fallback");
        }

        try {
            return fallback.load();
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new IOException(primary.describe() + " failed (" + primaryReason + ") and "
                    + fallback.describe() + " failed (" + reason(e) + ")", e);
        }
    }

    @Override
    public String describe() {
        return primary.describe() + ", falling back to " + fallback.describe();
    }

    @Override
    public void cancel() {
        primary.cancel();
        fallback.cancel();
    }

    private static String reason(Exception e) {
        String m = e.getMessage();
        return (m == null || m.isBlank()) ? e.getClass().getSimpleName() : m;
    }

    private static void log(String msg) {
        System.out.println("[questions] " + msg);
    }
}
