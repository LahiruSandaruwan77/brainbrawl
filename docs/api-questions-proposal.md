# Proposal: online questions from the Open Trivia Database

**Status:** local prototype on branch `local-api-questions` (built from
`fix/demo-bugs`). Not pushed, not merged, and not approved by the team yet.
Please review it before we decide whether to merge.

## In one paragraph

Today every game replays the same 10 questions from `questions.txt` in the same
order. With this change, the server fetches 10 new multiple-choice questions from
the [Open Trivia Database](https://opentdb.com) before each game. If that fails
for any reason, it uses the local file, shuffled. The wire protocol, the client,
scoring, and the game state machine are unchanged.

## What changes

| Area | Before | After |
|---|---|---|
| Question source | `questions.txt`, fixed order | API by default, local file as fallback (shuffled every game) |
| Sets per server run | One set, replayed | A new set for every game |
| Loading | Once, in `main` | First set at startup; each next set on a background thread after a game ends or is abandoned |
| Server arguments | `[port] [file]` | `[port] [file] [--offline]` (any order). A file means only that file. `--offline` skips the API. |
| Start while loading | n/a | The request is remembered and players can keep joining; the game starts when the set arrives |
| Engine API | Question list fixed in the constructor | New `setQuestions(list)`, allowed only in `LOBBY` |
| Question ids | From the file (`q01`…) | API questions get `api1`, `api2`, … and no id repeats while the server runs |
| Time limit | From the file | API questions: easy 10 s, medium 12 s, hard 15 s. File questions keep their own limits. |

Unchanged: the protocol messages and framing, the JavaFX client, scoring and
tie-breaks, the lobby countdown rules, and the reset after each game.

## How it works

```
                    STARTUP (main thread, before the Selector loop)
                    QuizServer constructor ── source.load() ──► set #1 ready
                                                     │
                                                     ▼
 ┌──────────────────────── Selector thread (only thread that touches the engine) ───────────┐
 │                                                                                          │
 │  start request (lobby timer or "start")                                                  │
 │      ├─ set ready ─► engine.setQuestions(set); engine.start()   (set is used up)         │
 │      └─ not ready ─► remember the request, keep accepting JOINs, log it                  │
 │                                                                                          │
 │  game FINISHED, or everyone left ─► engine.reset() ─► submit load task ───────┐          │
 │                                                                               │          │
 │  each loop: poll loadedSets ◄─────────────────────────────┐                   │          │
 │      ├─ success ─► next set ready; run the remembered start if it still holds │          │
 │      └─ failure ─► log "!! NO QUESTIONS AVAILABLE", retry on next start       │          │
 └───────────────────────────────────────────────────────────┼───────────────────┼──────────┘
                                                             │                   ▼
                       loadedSets queue + selector.wakeup()  │   ┌─ "question-loader" thread (1, daemon) ─┐
                                                             └───┤ FallbackQuestionSource.load():         │
                                                                 │   ApiQuestionSource (wait for the 5 s  │
                                                                 │   gap, GET, check, parse, shuffle)     │
                                                                 │   on any failure ─► FileQuestionSource │
                                                                 │ never touches the engine or sessions   │
                                                                 └────────────────────────────────────────┘
```

The hand-off is the same pattern as console commands: a `ConcurrentLinkedQueue`
plus `selector.wakeup()`. There is at most one load at a time.

### The API request (`ApiQuestionSource`)

1. If the previous request started less than 5 s ago, wait (on the loader thread).
2. `GET https://opentdb.com/api.php?amount=10&type=multiple&encode=url3986`
   with `HttpURLConnection` and 5 s connect and read timeouts. This is the
   URL-connection concept for the report.
3. Require HTTP 200 and `"response_code": 0`.
4. Parse with Gson. Percent-decode every text field as UTF-8 (a literal `+`
   stays `+`), then replace `|` with `/` and CR/LF with a space so the
   protocol cannot break.
5. Shuffle the correct answer and the 3 incorrect answers into A–D. The `Random`
   is injected, so tests are deterministic.
6. Skip any malformed item. If no item is usable, the reply counts as an "empty result".

These all fall back to the local file, with the reason logged: network error,
timeout, bad HTTP status, nonzero `response_code`, malformed JSON, empty result.
There are no retry loops: one API attempt per load.

## Files changed, by owning member

| Member | File | Change |
|---|---|---|
| 3 (game) | `game/QuestionSource.java` | **New.** Interface: `load()`, `describe()`, `cancel()` |
| 3 | `game/ApiQuestionSource.java` | **New.** HTTP + Gson + decoding + shuffling + rate limit |
| 3 | `game/FileQuestionSource.java` | **New.** Reuses `QuestionLoader` and shuffles on each load. Has the default file lookup, moved from `QuizServer.loadQuestions` |
| 3 | `game/FallbackQuestionSource.java` | **New.** Tries the API once, then the file |
| 3 | `game/GameEngine.java`, `game/QuizGameEngine.java` | `setQuestions(list)`, LOBBY only (+25 lines) |
| 3 | `test/.../game/*` (5 new files + sample JSON) | 46 new tests, including a local HTTP test server |
| 1 (server) | `server/QuizServer.java` | Loader thread, result queue, delayed start, options, shutdown. `loadQuestions` removed. The `List` constructor is unchanged. |
| 1 | `test/.../server/QuizServerQuestionLoadingTest.java` | **New.** 16 tests |
| 1 (integration) | `pom.xml` | Adds Gson |
| all | `README.md`, this file | Docs and credit |
| 2, 4, 5 | — | **No changes** (protocol, sessions and client untouched) |

Existing tests are unchanged and all pass. Commits keep the two packages apart:
3 commits in `game` (Member 3), 2 commits in `server` (Member 1), 1 docs commit.

## New dependency

`com.google.code.gson:gson:2.11.0`: Apache License 2.0, about 290 KB, from
Maven Central. Only `ApiQuestionSource` uses it.

- Maven users notice nothing.
- The README's **"Without Maven"** commands now need `gson-2.11.0.jar` on the
  class path (the README shows how). Anyone building by hand for the demo must
  have the jar.

## Risks and limitations

1. **Demo-day network.** Without internet, each load waits for the connect
   timeout (up to 5 s; a stalled reply can add another 5 s) and then uses the
   file. At startup this delays the "Listening" message. After a game it happens
   in the background, so normally nobody notices. **For the live demo, consider
   `--offline`** so timing is predictable.
2. **Waiting players see nothing.** If someone types `start` while a set is still
   loading, clients get no message until the game starts, because the protocol
   is unchanged. Worst case is about 15 s: the 5 s gap plus 10 s of timeouts.
   Only the server console explains the delay.
3. **If both the API and the file fail,** the lobby just waits. The server logs
   `!! NO QUESTIONS AVAILABLE` and retries on the next `start`, or when a new
   lobby countdown ends (one retry per countdown, never a tight loop).
4. **Rate limit.** The API allows one request per 5 s per IP. We start two
   requests at least 5 s apart. If several servers share one IP (a lab), the API
   may still answer `response_code 5`, and then we use the file.
5. **Hidden JDK retry.** `HttpURLConnection` may silently resend a GET once if a
   connection breaks mid-request (not on timeout). Our code never retries, but
   in that rare case one load could make two HTTP requests.
6. **Content we don't control.** Questions are community-written. Some are
   obscure or US-centric, and some answers are long. **The JavaFX layout has not
   been checked with long API text** (Member 5 may want to look). We do not
   choose categories or difficulty (out of scope).
7. **Partial or odd sets.** Malformed items are skipped, so a game may have
   fewer than 10 questions. An unknown difficulty gets 12 s.
8. **Ids from the file repeat between games** (`q01` …). Only API ids are unique
   per run. Stale answers from an old game are still blocked, because the reset
   un-joins old connections. This is the same as today.
9. **Licence.** Open Trivia Database content is CC BY-SA 4.0. The README credits
   it. **If the report or slides show API questions, credit them there too**,
   and ShareAlike applies to any adapted question material we publish.
10. **Shutdown.** `quit` interrupts the loader and closes an in-flight HTTP
    connection, then waits at most 2 s. The loader is a daemon thread, so it
    can never keep the JVM alive.
11. **Privacy.** Each request sends only the query above, with a generic
    `User-Agent: BrainBrawl-quiz-server`. No player data leaves the server. The
    API sees the server's public IP.
12. **Build time.** The new server tests add about 27 s to `mvn test`
    (each game has a 3 s reveal pause).

## Testing

- `mvn clean test`: **139 tests, 0 failures** (77 existing + 62 new). No test
  needs the internet: parsing uses sample JSON, HTTP uses a local
  `com.sun.net.httpserver` server, and the server tests use a scripted fake source.
- New coverage: parsing; percent-decoding (non-ASCII, emoji, literal `+`, bad
  escapes); removal of `|`, CR and LF; answer shuffling; ids; every fallback
  case; timeout; rate limit; command options; different sets in two consecutive
  games; start (console and timer) while loading; players joining during a slow
  load; a pending start dropped when players leave; both sources failing; clean
  shutdown during a load.
- One manual run against the real API: 10 questions fetched at startup.

## Decisions needed from the team

1. Accept the Gson dependency? The alternative is a hand-written JSON parser
   (more code for us to own).
2. Should the API stay the default, or should `--offline` be the default and
   online be opt-in?
3. Should the client show a "loading questions…" state? That would be a
   protocol change, so it needs Member 2 and Member 5.
