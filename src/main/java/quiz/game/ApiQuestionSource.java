package quiz.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Owner: Member 3.
 * Downloads a fresh question set from the Open Trivia Database
 * (<a href="https://opentdb.com">opentdb.com</a>, CC BY-SA 4.0) with a plain
 * {@link HttpURLConnection}, to demonstrate a Java URL connection next to the
 * NIO sockets used by the game server.
 *
 * <p>One {@link #load()} = at most one HTTP GET. There is no retry: any failure
 * becomes an {@link IOException} whose message says why, and the caller
 * (usually {@link FallbackQuestionSource}) decides what to do.
 *
 * <p>Steps:
 * <ol>
 *   <li>Wait until {@value #MIN_REQUEST_GAP_MS} ms have passed since the
 *       previous request started (the API allows one request per 5 s per IP).</li>
 *   <li>GET the URL with {@value #TIMEOUT_MS} ms connect and read timeouts.</li>
 *   <li>Require HTTP 200 and {@code "response_code": 0}.</li>
 *   <li>Parse with Gson. Every text field is RFC 3986 percent-encoded
 *       ({@code encode=url3986}); decode it as UTF-8, then replace {@code |},
 *       CR and LF, which would break the pipe/newline wire protocol.</li>
 *   <li>Shuffle the correct and three incorrect answers into A–D and set
 *       {@code correctIndex} to wherever the correct one landed.</li>
 *   <li>Give each question an id that is never reused in this server run, so a
 *       stale ANSWER from an old game can never match a later question.</li>
 * </ol>
 */
public final class ApiQuestionSource implements QuestionSource {

    /** Ten multiple-choice questions, every string percent-encoded (RFC 3986). */
    public static final String DEFAULT_URL =
            "https://opentdb.com/api.php?amount=10&type=multiple&encode=url3986";

    /** Connect timeout and read timeout, each. */
    public static final int TIMEOUT_MS = 5_000;

    /** Minimum time between the starts of two requests. */
    public static final long MIN_REQUEST_GAP_MS = 5_000L;

    /** Per-question time limits by difficulty. */
    static final int EASY_SEC = 10, MEDIUM_SEC = 12, HARD_SEC = 15;

    /** A ten-question reply is ~5 KB; refuse anything absurdly large. */
    static final int MAX_BODY_BYTES = 1 << 20;

    /** Prefix of generated question ids: api1, api2, ... */
    static final String ID_PREFIX = "api";

    /** Injectable sleep so tests can check the rate limit without waiting. */
    @FunctionalInterface
    interface Sleeper { void sleep(long millis) throws InterruptedException; }

    private final URL url;
    private final Random random;
    private final LongSupplier clockMillis;
    private final Sleeper sleeper;
    private final int timeoutMs;

    /** Next question id number. Never reset, so ids are unique for this source's lifetime. */
    private final AtomicLong nextId = new AtomicLong(1);

    /** Start time of the previous request; {@code null} before the first one. */
    private Long lastRequestAt;

    /** The connection in flight, so {@link #cancel()} can abort it from another thread. */
    private volatile HttpURLConnection active;
    private volatile boolean closed;

    /** Production source: the real API URL, real clock, 5 s timeouts. */
    public ApiQuestionSource(Random random) {
        this(DEFAULT_URL, random, () -> System.nanoTime() / 1_000_000L, Thread::sleep, TIMEOUT_MS);
    }

    /** Test constructor: any URL (e.g. a local test server), fake clock and sleeper, short timeouts. */
    ApiQuestionSource(String url, Random random, LongSupplier clockMillis, Sleeper sleeper, int timeoutMs) {
        try {
            this.url = URI.create(url).toURL();
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalArgumentException("bad API URL: " + url, e);
        }
        this.random = random;
        this.clockMillis = clockMillis;
        this.sleeper = sleeper;
        this.timeoutMs = timeoutMs;
    }

    @Override
    public String describe() {
        return "Open Trivia Database";
    }

    @Override
    public synchronized List<Question> load() throws IOException {
        waitForRateLimit();
        String body = fetch();
        List<Question> questions = parse(body);
        log("Fetched " + questions.size() + " questions from " + describe() + ".");
        return questions;
    }

    /** Abort an in-flight request (closes its socket) and refuse further loads. */
    @Override
    public void cancel() {
        closed = true;
        HttpURLConnection c = active;
        if (c != null) c.disconnect();
    }

    // ── 1. Rate limit ─────────────────────────────────────────────────────

    private void waitForRateLimit() throws IOException {
        if (lastRequestAt != null) {
            long wait = lastRequestAt + MIN_REQUEST_GAP_MS - clockMillis.getAsLong();
            if (wait > 0) {
                log("Waiting " + wait + " ms before the next API request (5 s minimum gap).");
                try {
                    sleeper.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("interrupted while waiting for the API rate limit");
                }
            }
        }
        if (closed || Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("question source closed");
        }
        lastRequestAt = clockMillis.getAsLong();   // counts even if the request then fails
    }

    // ── 2. HTTP GET ───────────────────────────────────────────────────────

    private String fetch() throws IOException {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod("GET");
        conn.setUseCaches(false);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "BrainBrawl-quiz-server");
        active = conn;
        try {
            int status = conn.getResponseCode();             // connects, sends, reads the status line
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP status " + status);
            }
            try (InputStream in = conn.getInputStream()) {
                byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
                if (bytes.length > MAX_BODY_BYTES) {
                    throw new IOException("reply larger than " + MAX_BODY_BYTES + " bytes");
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } catch (SocketTimeoutException e) {
            throw new IOException("timed out (" + timeoutMs + " ms limit): " + e.getMessage(), e);
        } catch (IOException e) {
            if (closed) throw new InterruptedIOException("question source closed during the request");
            throw e;
        } finally {
            active = null;
            conn.disconnect();
        }
    }

    // ── 3. JSON → questions ───────────────────────────────────────────────

    /**
     * Parse an API reply. Package-private so tests can feed sample JSON.
     *
     * @throws IOException for malformed JSON, a nonzero response_code, or no usable question
     */
    List<Question> parse(String body) throws IOException {
        JsonObject root;
        try {
            JsonElement el = JsonParser.parseString(body);
            if (!el.isJsonObject()) throw new IOException("malformed JSON: top level is not an object");
            root = el.getAsJsonObject();
        } catch (JsonParseException e) {
            throw new IOException("malformed JSON: " + e.getMessage(), e);
        }

        JsonElement rc = root.get("response_code");
        if (rc == null || !rc.isJsonPrimitive() || !rc.getAsJsonPrimitive().isNumber()) {
            throw new IOException("malformed JSON: missing response_code");
        }
        int code = rc.getAsInt();
        if (code != 0) {
            throw new IOException("API response_code " + code + " (" + responseCodeMeaning(code) + ")");
        }

        JsonElement results = root.get("results");
        if (results == null || !results.isJsonArray()) {
            throw new IOException("malformed JSON: missing results array");
        }

        List<Question> questions = new ArrayList<>();
        JsonArray items = results.getAsJsonArray();
        for (int i = 0; i < items.size(); i++) {
            try {
                questions.add(toQuestion(items.get(i)));
            } catch (IllegalArgumentException e) {
                log("Skipped API question " + (i + 1) + ": " + e.getMessage());
            }
        }
        if (questions.isEmpty()) {
            throw new IOException("API returned no usable questions (" + items.size() + " in reply)");
        }
        return List.copyOf(questions);
    }

    private Question toQuestion(JsonElement el) {
        if (!el.isJsonObject()) throw new IllegalArgumentException("not a JSON object");
        JsonObject o = el.getAsJsonObject();

        String type = o.has("type") ? clean(string(o, "type")) : "multiple";
        if (!type.equals("multiple")) throw new IllegalArgumentException("type is " + type + ", not multiple");

        String text    = clean(string(o, "question"));
        String correct = clean(string(o, "correct_answer"));

        JsonElement inc = o.get("incorrect_answers");
        if (inc == null || !inc.isJsonArray() || inc.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("incorrect_answers must be an array of 3");
        }
        List<String> answers = new ArrayList<>(4);
        for (JsonElement a : inc.getAsJsonArray()) answers.add(clean(stringValue(a, "incorrect_answers")));
        answers.add(correct);                                   // index 3 = correct, before shuffling

        // Shuffle positions, not strings, so a duplicate answer text cannot confuse correctIndex.
        List<Integer> order = new ArrayList<>(List.of(0, 1, 2, 3));
        Collections.shuffle(order, random);
        List<String> options = new ArrayList<>(4);
        for (int idx : order) options.add(answers.get(idx));
        int correctIndex = order.indexOf(3);

        String difficulty = o.has("difficulty") ? clean(string(o, "difficulty")) : "medium";
        int seconds = switch (difficulty) {
            case "easy" -> EASY_SEC;
            case "hard" -> HARD_SEC;
            default     -> MEDIUM_SEC;                          // "medium" and anything unexpected
        };

        return new Question(ID_PREFIX + nextId.getAndIncrement(), text, List.copyOf(options), correctIndex, seconds);
    }

    private static String string(JsonObject o, String field) {
        JsonElement el = o.get(field);
        if (el == null) throw new IllegalArgumentException("missing " + field);
        return stringValue(el, field);
    }

    private static String stringValue(JsonElement el, String field) {
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(field + " is not a string");
        }
        return el.getAsString();
    }

    // ── 4. Text clean-up ──────────────────────────────────────────────────

    /** Percent-decode as UTF-8, then make the text safe for the wire protocol. */
    static String clean(String encoded) {
        String s = sanitize(percentDecode(encoded));
        if (s.isEmpty()) throw new IllegalArgumentException("empty text");
        return s;
    }

    /**
     * RFC 3986 percent-decoding. Unlike {@link java.net.URLDecoder}, which is
     * for HTML forms, a literal {@code +} stays {@code +} (a space is {@code %20}).
     * The bytes are decoded strictly as UTF-8.
     */
    static String percentDecode(String s) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); ) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length()) {
                    throw new IllegalArgumentException("truncated percent escape");
                }
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) throw new IllegalArgumentException("bad percent escape");
                bytes.write(hi << 4 | lo);
                i += 3;
            } else {
                int cp = s.codePointAt(i);
                bytes.writeBytes(new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8));
                i += Character.charCount(cp);
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("invalid UTF-8 after percent-decoding");
        }
    }

    /** Replace the protocol's reserved characters: '|' → '/', CR/LF → space; then trim. */
    static String sanitize(String s) {
        return s.replace('|', '/')
                .replace("\r\n", " ")
                .replace('\r', ' ')
                .replace('\n', ' ')
                .strip();
    }

    static String responseCodeMeaning(int code) {
        return switch (code) {
            case 1 -> "no results";
            case 2 -> "invalid parameter";
            case 3 -> "token not found";
            case 4 -> "token empty";
            case 5 -> "rate limit";
            default -> "unknown";
        };
    }

    private static void log(String msg) {
        System.out.println("[questions] " + msg);
    }
}
