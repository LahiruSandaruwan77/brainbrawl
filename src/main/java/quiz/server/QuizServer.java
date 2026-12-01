package quiz.server;

import quiz.common.Message;
import quiz.common.Protocol;
import quiz.game.ApiQuestionSource;
import quiz.game.FallbackQuestionSource;
import quiz.game.FileQuestionSource;
import quiz.game.GameListener;
import quiz.game.Question;
import quiz.game.QuestionSource;
import quiz.game.QuizGameEngine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Owner: Member 1.
 *
 * <h2>BrainBrawl server: many clients on ONE thread with a NIO {@link Selector}</h2>
 *
 * <pre>
 *                    ┌───────────────── Selector ─────────────────┐
 *   new client ───►  │ ServerSocketChannel   OP_ACCEPT            │
 *   client 1   ───►  │ SocketChannel #1      OP_READ (+OP_WRITE)  │ ──► one thread
 *   client 2   ───►  │ SocketChannel #2      OP_READ (+OP_WRITE)  │     runs the loop
 *   ...              └────────────────────────────────────────────┘
 * </pre>
 *
 * <p>The loop in {@link #run()} does this forever:
 * <ol>
 *   <li>{@code selector.select(200)} — sleep until a channel is ready OR 200 ms pass.
 *       We never block forever, because the game engine is time-driven.</li>
 *   <li>For each ready key: accept a new client, read from a client, or finish
 *       writing to a client whose socket buffer was full.</li>
 *   <li>Pick up a question set finished by the loader thread (handed over via a queue).</li>
 *   <li>Run console commands (typed on another thread, handed over via a queue).</li>
 *   <li>{@code engine.tick(now)} — lets the engine end rounds / move to the next question.</li>
 *   <li>Reset to a fresh lobby once the game is over or everyone has left.</li>
 *   <li>Auto-start the game when the lobby rule is met.</li>
 * </ol>
 *
 * <p>Because everything happens on one thread, the engine and the session maps
 * need no locks. There are two cross-thread hand-offs, both a thread-safe
 * queue plus {@code selector.wakeup()}: console commands, and question sets.
 *
 * <h3>A new question set for every game</h3>
 * <pre>
 *   startup ── load set #1 (main thread, before the loop runs)
 *   game ends / everyone left ── reset ──► "question-loader" thread: source.load()
 *                                              │ (API, else local file; may take seconds)
 *        selector thread ◄── loadedSets queue + selector.wakeup() ──┘
 *   start (timer or console) ── set ready?  yes → engine.setQuestions(set); engine.start()
 *                                           no  → remember the request, keep accepting
 *                                                 players, start when the set arrives
 * </pre>
 * The loader thread never touches the engine or the sessions. A set is used
 * for exactly one game, so a game never replays the previous game's set.
 *
 * <p>This class is also the engine's {@link GameListener}: when the engine wants
 * to send something, it calls {@link #broadcast} / {@link #sendTo}, and we turn
 * the {@link Message} into bytes on each client's write queue.
 */
public class QuizServer implements GameListener, Runnable, AutoCloseable {

    // ── Tunables ──────────────────────────────────────────────────────────

    /**
     * Lobby auto-start: the countdown runs this long, starting when the lobby
     * reaches {@link #MIN_PLAYERS}, so later players still get time to join.
     */
    public static final long LOBBY_WAIT_MS = 15_000L;

    /** Players needed to start the lobby countdown. ("start" on the console ignores this.) */
    public static final int MIN_PLAYERS = 2;

    /** select() timeout: the engine is ticked at least this often. */
    private static final long SELECT_TIMEOUT_MS = 200L;

    /** Longest player name we accept. */
    private static final int MAX_NAME_LENGTH = 20;


    // ── NIO core ──────────────────────────────────────────────────────────

    private final Selector selector;
    private final ServerSocketChannel serverChannel;

    // ── Game + players ────────────────────────────────────────────────────

    private final QuizGameEngine engine;
    private final long lobbyWaitMs;

    /** Joined players only, by username. Connected-but-not-joined clients live only in the Selector. */
    private final Map<String, ClientSession> sessionsByName = new LinkedHashMap<>();

    /**
     * When the lobby countdown started: the moment the joined-player count
     * reached {@link #MIN_PLAYERS}. -1 while fewer players are joined (no countdown).
     */
    private long countdownStartedAt = -1L;

    /** Last engine state we printed, so state changes show up on the console. */
    private QuizGameEngine.State lastPrintedState;

    /**
     * Clients whose write failed while the engine was in the middle of a
     * broadcast. We close them after the callback returns, so we never call
     * engine.leave() re-entrantly from inside the engine.
     */
    private final Set<ClientSession> pendingCloses = new LinkedHashSet<>();

    // ── Thread hand-off and shutdown ──────────────────────────────────────

    /** Console thread → selector thread. Thread-safe queue + selector.wakeup(). */
    private final Queue<String> consoleCommands = new ConcurrentLinkedQueue<>();

    // ── Question sets (one per game) ──────────────────────────────────────

    private static final String START_CONSOLE = "console";
    private static final String START_TIMER = "lobby timer";

    private final QuestionSource questionSource;

    /** Exactly ONE background thread runs every load after startup. */
    private final ExecutorService questionLoader = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "question-loader");
        t.setDaemon(true);                               // never keeps the JVM alive
        return t;
    });

    /** Loader thread → selector thread. Thread-safe queue + selector.wakeup(), like console commands. */
    private final Queue<LoadResult> loadedSets = new ConcurrentLinkedQueue<>();

    /** Result of one background load: a question set, or why there is none. */
    private record LoadResult(List<Question> questions, String error) { }

    // The three fields below are used by the selector thread only.

    /** The set for the next game; null while loading, after a failure, or once a game has used it. */
    private List<Question> nextSet;

    /** A background load is in flight (at most one at a time). */
    private boolean loading;

    /** A start request (console or lobby timer) waiting for {@link #nextSet}; null if none. */
    private String pendingStart;

    private volatile boolean running = true;
    private volatile boolean loopStarted = false;
    private final CountDownLatch loopFinished = new CountDownLatch(1);

    // ══════════════════════════════════════════════════════════════════════
    //  Start-up
    // ══════════════════════════════════════════════════════════════════════

    /**
     * Server that plays the same fixed question list in every game.
     *
     * @param port        TCP port, or 0 for "any free port" (used by tests)
     * @param questions   questions for every game
     * @param lobbyWaitMs lobby auto-start delay (normally {@link #LOBBY_WAIT_MS})
     */
    public QuizServer(int port, List<Question> questions, long lobbyWaitMs) throws IOException {
        this(port, fixedSource(questions), lobbyWaitMs);
    }

    /**
     * Opens the Selector and binds the listening socket right away, so the port
     * is ready (and {@link #getPort()} is known) before {@link #run()} starts.
     * Then loads the first question set on the calling thread. If that fails,
     * the server still starts and tries again on the first start request.
     *
     * @param port           TCP port, or 0 for "any free port" (used by tests)
     * @param questionSource gives a new question set before every game
     * @param lobbyWaitMs    lobby auto-start delay (normally {@link #LOBBY_WAIT_MS})
     */
    public QuizServer(int port, QuestionSource questionSource, long lobbyWaitMs) throws IOException {
        this.questionSource = questionSource;
        this.engine = new QuizGameEngine(List.of(), this);   // engine calls back into us
        this.lobbyWaitMs = lobbyWaitMs;
        this.lastPrintedState = engine.getState();

        // 1. One Selector watches every channel.
        selector = Selector.open();

        // 2. Listening socket, NON-BLOCKING, registered for OP_ACCEPT.
        serverChannel = ServerSocketChannel.open();
        serverChannel.bind(new InetSocketAddress(port));
        serverChannel.configureBlocking(false);              // required before register()
        serverChannel.register(selector, SelectionKey.OP_ACCEPT);

        // 3. First question set, before the Selector loop runs (so blocking is fine here).
        LoadResult first = loadQuestionSet();
        if (first.questions() != null) {
            nextSet = first.questions();
            log("Question set ready: " + nextSet.size() + " questions.");
        } else {
            logNoQuestions(first.error());
        }
    }

    /** The same list for every game (used by the list constructor and tests). */
    private static QuestionSource fixedSource(List<Question> questions) {
        List<Question> copy = List.copyOf(questions);
        return new QuestionSource() {
            @Override public List<Question> load() { return copy; }
            @Override public String describe() { return "fixed question list"; }
        };
    }

    /** The port we are actually listening on (useful when constructed with port 0). */
    public int getPort() {
        return serverChannel.socket().getLocalPort();
    }

    // ══════════════════════════════════════════════════════════════════════
    //  The Selector loop
    // ══════════════════════════════════════════════════════════════════════

    @Override
    public void run() {
        loopStarted = true;
        log("Listening on port " + getPort() + " — waiting for players.");
        try {
            while (running) {
                // Wait for ready channels, but at most 200 ms so the game clock keeps moving.
                selector.select(SELECT_TIMEOUT_MS);
                if (!running) break;

                // Handle every channel that is ready right now.
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();                 // must remove, or we'd see it again next time
                    handleKey(key);
                }

                long now = System.currentTimeMillis();
                collectLoadedSets(now);                  // before commands, so "start" sees a new set
                runConsoleCommands();

                // Drive the time-based game engine after EVERY wake-up.
                engine.tick(now);
                maybeResetGame();
                maybeAutoStart(now);

                closePendingClients();
                printStateChange();
            }
        } catch (IOException e) {
            log("Selector failed: " + e.getMessage());
        } finally {
            closeEverything();
            loopFinished.countDown();
            log("Server stopped.");
        }
    }

    /** Dispatch one ready key. One bad client must never take the server down. */
    private void handleKey(SelectionKey key) {
        try {
            if (key.isValid() && key.isAcceptable()) accept();
            if (key.isValid() && key.isReadable())   read(key);
            if (key.isValid() && key.isWritable())   ((ClientSession) key.attachment()).flush();
        } catch (IOException | RuntimeException e) {
            // Anything unexpected from this client: drop the client, keep serving others.
            if (key.attachment() instanceof ClientSession s) {
                disconnect(s, "error: " + e);
            } else {
                log("Accept failed: " + e);
            }
        }
    }

    // ── OP_ACCEPT ─────────────────────────────────────────────────────────

    /** A new client is waiting: accept it, make it non-blocking, watch it for OP_READ. */
    private void accept() throws IOException {
        SocketChannel client = serverChannel.accept();   // non-blocking: may return null
        if (client == null) return;

        client.configureBlocking(false);
        ClientSession session = new ClientSession(client);
        // The session rides along as the key's attachment, so read() can find it.
        session.register(selector);
        log("Connection from " + session.getRemoteAddress());
    }

    // ── OP_READ ───────────────────────────────────────────────────────────

    /**
     * Read whatever bytes have arrived and process every COMPLETE line.
     *
     * <p>TCP is a byte stream: one read() may hold half a line, or three lines.
     * The read buffer keeps leftover bytes between calls:
     * <pre>
     *   read()   → bytes appended to buffer        (buffer in "write mode")
     *   flip()   → switch to "read mode"
     *   take each "...\n" line out of it
     *   compact()→ move the unfinished tail to the front, back to "write mode"
     * </pre>
     */
    private void read(SelectionKey key) throws IOException {
        ClientSession session = (ClientSession) key.attachment();
        ByteBuffer buf = session.getReadBuffer();

        int n = session.getChannel().read(buf);
        if (n == -1) {                                   // client closed its socket
            disconnect(session, "client closed connection");
            return;
        }

        for (String line : Protocol.readFrames(buf)) {
            handleLine(session, line);
            if (!session.getChannel().isOpen()) return;  // handling may have closed it
        }

        // Buffer completely full and still no '\n' → line is too long. Protect the server.
        if (!buf.hasRemaining()) {
            disconnect(session, "line longer than " + ClientSession.READ_BUFFER_SIZE + " bytes");
        }
    }

    // ── Protocol handling ─────────────────────────────────────────────────

    /** Handle one complete text line from a client. */
    private void handleLine(ClientSession session, String line) {
        if (line.isBlank()) return;                      // ignore empty keep-alive lines

        Message message = Message.decode(line);
        switch (message.getType()) {
            case Protocol.JOIN   -> handleJoin(session, message.getFields());
            case Protocol.ANSWER -> handleAnswer(session, message.getFields());
            default              -> sendError(session, "unknown command");
        }
    }

    /** JOIN|name */
    private void handleJoin(ClientSession session, String[] fields) {
        if (session.getName() != null) {
            log(session.getName() + " sent a second JOIN — ignored.");
            return;
        }
        if (fields.length != 1) {
            sendError(session, "malformed JOIN");
            return;
        }

        String name = fields[0].strip();
        // Pick a helpful reason first; the engine has the final say.
        if (engine.getState() != QuizGameEngine.State.LOBBY) {
            sendError(session, "game already started");
            return;
        }
        if (!isValidName(name)) {
            sendError(session, "invalid name");
            return;
        }
        if (!engine.join(name)) {
            sendError(session, "name taken");
            return;
        }

        session.setName(name);
        sessionsByName.put(name, session);
        // Enough players now? Start the countdown (once; later joins don't restart it).
        if (countdownStartedAt < 0 && sessionsByName.size() >= MIN_PLAYERS) {
            countdownStartedAt = System.currentTimeMillis();
        }

        send(session, new Message(Protocol.WELCOME, name));
        log(name + " joined.");
        printLobbyStatus();
    }

    /**
     * Server-side name check. The engine already rejects blank names, '|' and
     * newlines. We also reject ',' and ':' because SCORES is "name:pts,name:pts".
     * TODO(Member 3): once the engine rejects ',' and ':' this is just a safety net.
     */
    private static boolean isValidName(String name) {
        return !name.isEmpty()
                && name.length() <= MAX_NAME_LENGTH
                && name.chars().noneMatch(c -> c == '|' || c == ',' || c == ':' || Character.isISOControl(c));
    }

    /** ANSWER|questionId|choice */
    private void handleAnswer(ClientSession session, String[] fields) {
        if (session.getName() == null) {
            sendError(session, "join first");
            return;
        }
        if (fields.length != 2) {
            sendError(session, "malformed ANSWER");
            return;
        }
        // The engine silently ignores wrong question ids, late or duplicate answers.
        engine.submitAnswer(session.getName(), fields[0], fields[1].strip());
    }

    // ── Lobby / game start ────────────────────────────────────────────────

    /** Auto-start: ≥ MIN_PLAYERS joined and the countdown started ≥ lobbyWaitMs ago. */
    private void maybeAutoStart(long now) {
        if (pendingStart != null) return;                // already requested; waiting for questions
        if (!autoStartDue(now)) return;
        startGame(START_TIMER);
    }

    private boolean autoStartDue(long now) {
        return engine.getState() == QuizGameEngine.State.LOBBY
                && sessionsByName.size() >= MIN_PLAYERS
                && countdownStartedAt >= 0
                && now - countdownStartedAt >= lobbyWaitMs;
    }

    /**
     * Start the next game with the next question set. If that set is not ready
     * yet, remember the request (players can keep joining) and start when it
     * arrives; see {@link #collectLoadedSets}. Never reuses the previous set.
     */
    private void startGame(String reason) {
        if (engine.getState() != QuizGameEngine.State.LOBBY) {
            log("Cannot start: game is " + engine.getState() + ".");
            return;
        }
        if (sessionsByName.isEmpty()) {
            log("Cannot start: no players have joined.");
            return;
        }
        if (nextSet == null) {
            if (pendingStart == null || START_CONSOLE.equals(reason)) {
                pendingStart = reason;                   // a console request beats a timer request
            }
            if (loading) {
                log("Start requested (" + reason + "), but the next question set is still loading."
                        + " Players can keep joining; the game starts when the set arrives.");
            } else {
                log("Start requested (" + reason + "), but there is no question set. Loading one now;"
                        + " the game starts when it arrives.");
                loadNextSetInBackground();
            }
            return;
        }

        List<Question> set = nextSet;
        nextSet = null;                                  // one set = one game
        pendingStart = null;
        engine.setQuestions(set);
        log("Starting game (" + reason + ") with " + sessionsByName.keySet()
                + ", " + set.size() + " questions.");
        engine.start();   // engine broadcasts the first QUESTION through us
    }

    // ── Question sets: background loading ────────────────────────────────

    /**
     * Selector thread: ask the "question-loader" thread for the next set. At most
     * one load runs at a time. The result comes back via {@link #loadedSets}.
     */
    private void loadNextSetInBackground() {
        if (loading || !running) return;
        loading = true;
        nextSet = null;
        log("Loading the next question set in the background (" + questionSource.describe() + ").");
        questionLoader.execute(() -> {
            // Runs on the loader thread: may block, must not touch engine or sessions.
            LoadResult result;
            try {
                result = loadQuestionSet();
            } catch (InterruptedIOException e) {
                return;                                  // shutting down
            }
            if (!running) return;
            loadedSets.add(result);
            try {
                selector.wakeup();                       // run collectLoadedSets() now
            } catch (RuntimeException ignored) {
                // selector closed by a concurrent shutdown: nothing to wake
            }
        });
    }

    /** Load one set from the source. Blocks. Never throws except on interrupt. */
    private LoadResult loadQuestionSet() throws InterruptedIOException {
        try {
            List<Question> questions = questionSource.load();
            if (questions == null || questions.isEmpty()) {
                return new LoadResult(null, "the question source returned no questions");
            }
            return new LoadResult(List.copyOf(questions), null);
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            String m = e.getMessage();
            return new LoadResult(null, m == null || m.isBlank() ? e.toString() : m);
        }
    }

    /**
     * Selector thread: take finished loads off the queue. On success the set
     * becomes {@link #nextSet} and a waiting start request runs if its
     * conditions still hold. On failure, log it and wait for the next start request.
     */
    private void collectLoadedSets(long now) {
        LoadResult result;
        while ((result = loadedSets.poll()) != null) {
            loading = false;
            String pending = pendingStart;
            pendingStart = null;

            if (result.questions() != null) {
                nextSet = result.questions();
                log("Next question set ready: " + nextSet.size() + " questions.");
                if (START_CONSOLE.equals(pending)) {
                    startGame(START_CONSOLE);
                } else if (START_TIMER.equals(pending)) {
                    if (autoStartDue(now)) {
                        startGame(START_TIMER);
                    } else {
                        log("Not starting: the lobby countdown is no longer running.");
                    }
                }
            } else {
                logNoQuestions(result.error());
                if (countdownStartedAt >= 0) {
                    // Counts as the next start request: one retry per countdown, never a tight loop.
                    countdownStartedAt = now;
                    log("Lobby countdown restarted; it will try loading again when it ends.");
                }
            }
        }
    }

    private void logNoQuestions(String reason) {
        log("!! NO QUESTIONS AVAILABLE: " + reason);
        log("!! The server keeps running. Loading is retried on the next start request"
                + " (type 'start', or wait for the lobby countdown).");
    }

    /** Stop the loader thread: interrupt it, abort any HTTP request, wait briefly. */
    private void stopQuestionLoader() {
        questionLoader.shutdownNow();                    // interrupts a load that is waiting
        questionSource.cancel();                         // closes an HTTP request in progress
        try {
            if (!questionLoader.awaitTermination(2, TimeUnit.SECONDS)) {
                log("Question loader still busy after 2 s; it is a daemon thread and will not keep the JVM alive.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** For tests: true once the loader thread has fully stopped. */
    boolean isQuestionLoaderTerminated() {
        return questionLoader.isTerminated();
    }

    /**
     * Go back to an empty lobby so the next game can start without a restart.
     * Runs when the game is FINISHED (END is already on every player's write
     * queue, because broadcast() enqueues synchronously), or when no joined
     * players remain during QUESTION or REVEAL.
     *
     * <p>Old connections are NOT closed: closing would drop a queued END that
     * a slow client has not received yet. Instead we forget their names, so
     * they are "unjoined" again and get nothing from the next game. (The
     * JavaFX client closes its own connection after END.)
     */
    private void maybeResetGame() {
        QuizGameEngine.State state = engine.getState();
        boolean finished  = state == QuizGameEngine.State.FINISHED;
        boolean abandoned = (state == QuizGameEngine.State.QUESTION || state == QuizGameEngine.State.REVEAL)
                && sessionsByName.isEmpty();
        if (!finished && !abandoned) return;

        printStateChange();                              // show the "-> FINISHED" step too
        log(finished ? "Game over — resetting the lobby for a new game."
                     : "All players left mid-game — resetting the lobby for a new game.");

        for (ClientSession s : sessionsByName.values()) {
            s.setName(null);                             // old connection: no longer a player
        }
        sessionsByName.clear();
        countdownStartedAt = -1L;                        // fresh lobby: no countdown yet
        pendingStart = null;
        engine.reset();

        printStateChange();
        loadNextSetInBackground();                       // the next game gets a new set
        printLobbyStatus();
    }

    private void printLobbyStatus() {
        if (engine.getState() != QuizGameEngine.State.LOBBY) return;
        int n = sessionsByName.size();
        String status = "Lobby: " + n + " player(s) " + sessionsByName.keySet();
        if (n < MIN_PLAYERS || countdownStartedAt < 0) {
            status += " — countdown starts when " + MIN_PLAYERS + " players have joined (or type 'start').";
        } else {
            long left = Math.max(0, lobbyWaitMs - (System.currentTimeMillis() - countdownStartedAt));
            status += " — countdown running, auto-start in " + (left + 999) / 1000 + "s (or type 'start').";
        }
        log(status);
    }

    private void printStateChange() {
        QuizGameEngine.State now = engine.getState();
        if (now != lastPrintedState) {
            log("Game state: " + lastPrintedState + " -> " + now);
            lastPrintedState = now;
        }
    }

    // ── Console commands (other thread → selector thread) ────────────────

    /**
     * Thread-safe: queue a console command for the selector thread and wake it
     * up so it runs straight away instead of after the select() timeout.
     * Also used by tests to type "start".
     */
    public void submitConsoleCommand(String command) {
        consoleCommands.add(command.strip());
        selector.wakeup();
    }

    /** Runs on the selector thread. */
    private void runConsoleCommands() {
        String cmd;
        while ((cmd = consoleCommands.poll()) != null) {
            switch (cmd.toLowerCase()) {
                case "start"  -> startGame("console");
                case "status" -> {
                    log("State " + engine.getState() + ", players " + sessionsByName.keySet()
                            + ", next question set: " + (nextSet != null ? nextSet.size() + " questions ready"
                                                         : loading ? "loading" : "none (loads on next start)")
                            + (pendingStart != null ? ", start pending (" + pendingStart + ")" : ""));
                    for (ClientSession s : sessionsByName.values()) {
                        log(String.format("  %-20s queued=%d msg / %d B, sent=%d B%s",
                                s, s.getQueuedMessages(), s.getQueuedBytes(), s.getBytesSent(),
                                s.hasPendingWrites() ? "  (waiting for OP_WRITE)" : ""));
                    }
                    printLobbyStatus();
                }
                case "quit", "stop" -> stop();
                case ""       -> { }
                default       -> log("Commands: start | status | quit");
            }
        }
    }

    /** Daemon thread reading System.in; it only enqueues, never touches game state. */
    private void startConsoleThread() {
        Thread t = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    submitConsoleCommand(line);
                }
            } catch (IOException ignored) {
                // console closed — server keeps running
            }
        }, "console-reader");
        t.setDaemon(true);   // don't keep the JVM alive just for the console
        t.start();
    }

    // ══════════════════════════════════════════════════════════════════════
    //  GameListener: engine → network
    // ══════════════════════════════════════════════════════════════════════

    /** Send to every JOINED player. */
    @Override
    public void broadcast(Message m) {
        // Copy: a failed write may queue a close, and we never modify while iterating.
        for (ClientSession s : new ArrayList<>(sessionsByName.values())) {
            send(s, m);
        }
    }

    /** Send to one player by username (ignored if they've left). */
    @Override
    public void sendTo(String player, Message m) {
        ClientSession s = sessionsByName.get(player);
        if (s != null) send(s, m);
    }

    // ── Non-blocking writes (OP_WRITE) ────────────────────────────────────

    private void sendError(ClientSession session, String reason) {
        send(session, new Message(Protocol.ERROR, reason));
    }

    /**
     * Queue a message on the client's write queue (Member 4's ClientSession
     * does the non-blocking write and OP_WRITE handling).
     *
     * <p>If the write fails, or the client is so slow its queue is full, we
     * do NOT close it here: we may be inside an engine callback, and closing
     * calls engine.leave(). It is closed at the end of this loop iteration.
     */
    private void send(ClientSession session, Message m) {
        if (!session.isOpen() || pendingCloses.contains(session)) return;
        try {
            if (!session.enqueue(m.encode())) {
                pendingCloses.add(session);   // too slow: > MAX_QUEUED_BYTES waiting
            }
        } catch (IOException e) {
            pendingCloses.add(session);       // peer reset / broken pipe
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  Disconnect and shutdown
    // ══════════════════════════════════════════════════════════════════════

    /** Remove a client cleanly: tell the engine, cancel the key, close the socket. */
    private void disconnect(ClientSession session, String reason) {
        if (!session.isOpen()) return;                  // already done

        String name = session.getName();
        if (name != null) {
            sessionsByName.remove(name);
            engine.leave(name);
        }

        session.close();                                // cancel key, close socket, drop queue

        log((name != null ? name : "Unjoined client " + session.getRemoteAddress())
                + " disconnected (" + reason + ").");
        // Below MIN_PLAYERS: cancel the countdown; a fresh one starts when it is reached again.
        if (countdownStartedAt >= 0 && sessionsByName.size() < MIN_PLAYERS) {
            countdownStartedAt = -1L;
            if (engine.getState() == QuizGameEngine.State.LOBBY) {
                log("Lobby countdown cancelled: fewer than " + MIN_PLAYERS + " players.");
            }
        }
        if (name != null) printLobbyStatus();
    }

    /**
     * Close clients whose writes failed. Disconnecting calls engine.leave(),
     * which can broadcast again and mark more clients, so loop until none are left.
     */
    private void closePendingClients() {
        while (!pendingCloses.isEmpty()) {
            List<ClientSession> batch = new ArrayList<>(pendingCloses);
            pendingCloses.clear();
            for (ClientSession s : batch) {
                disconnect(s, s.getQueuedBytes() > 0 ? "too slow / write failed" : "write failed");
            }
        }
    }

    /** Thread-safe: ask the loop to exit. It wakes the selector so this is immediate. */
    public void stop() {
        running = false;
        questionSource.cancel();                         // don't let an HTTP request delay shutdown
        selector.wakeup();
    }

    /**
     * Stop the server and wait (up to 5 s) until every channel is closed.
     * Safe to call even if {@link #run()} was never started.
     */
    @Override
    public void close() {
        stop();
        if (loopStarted) {
            try {
                loopFinished.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } else {
            closeEverything();
        }
    }

    /** Stop the question loader, then close all client channels, the listening channel and the Selector. */
    private void closeEverything() {
        stopQuestionLoader();
        if (selector.isOpen()) {
            for (SelectionKey key : selector.keys()) {
                try { key.channel().close(); } catch (IOException ignored) { }
            }
        }
        try { serverChannel.close(); } catch (IOException ignored) { }
        try { selector.close(); } catch (IOException ignored) { }
        sessionsByName.clear();
    }

    private static void log(String msg) {
        System.out.println("[server] " + msg);
    }

    // ══════════════════════════════════════════════════════════════════════
    //  main
    // ══════════════════════════════════════════════════════════════════════

    static final String USAGE =
            "Usage: QuizServer [port] [questionsFile] [--offline]   (any order, all optional)";

    /** Parsed command line. {@code questionFile} is null unless one was given. */
    record Options(int port, String questionFile, boolean offline) { }

    /**
     * {@code [port] [questionsFile] [--offline]} in any order. A numeric
     * argument is the port; {@code --offline} skips the API; anything else is
     * the question file (the last one wins, as before).
     *
     * @throws IllegalArgumentException for an unknown {@code --option}
     */
    static Options parseArgs(String[] args) {
        int port = Protocol.PORT;
        String questionFile = null;
        boolean offline = false;
        for (String a : args) {
            if (a.equals("--offline")) offline = true;
            else if (a.startsWith("--")) throw new IllegalArgumentException("Unknown option " + a + "\n" + USAGE);
            else if (a.matches("\\d+")) port = Integer.parseInt(a);
            else questionFile = a;
        }
        return new Options(port, questionFile, offline);
    }

    /**
     * <ul>
     *   <li>a question file given: that file only (no API, no other file)</li>
     *   <li>{@code --offline}: the usual local file lookup only</li>
     *   <li>default: Open Trivia Database, falling back to the usual local file lookup</li>
     * </ul>
     */
    static QuestionSource buildQuestionSource(Options options, Random random) {
        if (options.questionFile() != null) {
            return new FileQuestionSource(Path.of(options.questionFile()), random);
        }
        QuestionSource local = FileQuestionSource.defaultLookup(random);
        if (options.offline()) return local;
        return new FallbackQuestionSource(new ApiQuestionSource(random), local);
    }

    /** See {@link #USAGE}. */
    public static void main(String[] args) throws Exception {
        Options options;
        try {
            options = parseArgs(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(2);
            return;
        }

        QuestionSource source = buildQuestionSource(options, new Random());
        log("Question source: " + source.describe() + ".");

        QuizServer server = new QuizServer(options.port(), source, LOBBY_WAIT_MS);
        log("Console commands: start | status | quit");
        server.startConsoleThread();
        server.run();                                    // the Selector loop runs on main
    }
}
