# Proposal: IT questions online from the Open Trivia Database

**Status:** local prototype on branch `local-api-questions` (built from
`fix/demo-bugs`). Not pushed, not merged, and not approved by the team yet.
Please review it before we decide whether to merge.

## In one paragraph

Today every game replays the same 10 general-knowledge questions from
`questions.txt` in the same order. With this change BrainBrawl becomes an **IT
quiz**. Before each game, the server fetches 10 new questions from the
[Open Trivia Database](https://opentdb.com) category "Science: Computers". It
uses a session token, so questions do not repeat during a server run. If that
fails, it picks 10 questions at random from a new local bank of 47 IT
questions. The wire protocol, the client, scoring and the game state machine
are unchanged.

## What changes

| Area | Before | After |
|---|---|---|
| Topic | General knowledge | IT only: networking, programming, databases, operating systems, hardware |
| Question source | `questions.txt`, fixed order | API category 18 by default, local file as fallback |
| Repeats within a run | Same 10 every game | API: a session token prevents repeats until the pool runs out. File: 10 random questions per game. |
| Local file | 10 general questions (`q01`–`q10`) | 47 IT questions (`it01`–`it47`); each game takes 10 at random (all, if fewer than 10) |
| Loading | Once, in `main` | Every load, the first one included, on a background thread; a new set for every game |
| Server arguments | `[port] [file]` | `[port] [file] [--offline]` (any order). A file means only that file. `--offline` skips the API. |
| Start while loading | n/a | The request is remembered and players can keep joining; the game starts when the set arrives (also right after startup) |
| Engine API | Question list fixed in the constructor | New `setQuestions(list)`, allowed only in `LOBBY` |
| Question ids | From the file | API questions get `api1`, `api2`, … and no id repeats while the server runs |
| Time limit | From the file | API questions: easy 10 s, medium 12 s, hard 15 s. File questions keep their own limits (10–15 s). |

Unchanged: the protocol messages and framing, the JavaFX client, scoring and
tie-breaks, the lobby countdown rules, and the reset after each game.

## How it works

```
 ┌──────────────────────── Selector thread (only thread that touches the engine) ───────────┐
 │                                                                                          │
 │  server starts ─────────────────────────────► submit load task ───────────────┐          │
 │  game FINISHED, or everyone left ─► engine.reset() ─► submit load task ───────┤          │
 │                                                                               │          │
 │  start request (lobby timer or "start")                                       │          │
 │      ├─ set ready ─► engine.setQuestions(set); engine.start()   (set is used up)         │
 │      └─ not ready ─► remember the request, keep accepting JOINs, log it       │          │
 │                                                                               │          │
 │  each loop: poll loadedSets ◄─────────────────────────────┐                   │          │
 │      ├─ success ─► next set ready; run the remembered start if it still holds │          │
 │      └─ failure ─► log "!! NO QUESTIONS AVAILABLE", retry on next start       │          │
 └───────────────────────────────────────────────────────────┼───────────────────┼──────────┘
                                                             │                   ▼
                       loadedSets queue + selector.wakeup()  │   ┌─ "question-loader" thread (1, daemon) ──┐
                                                             └───┤ FallbackQuestionSource.load():          │
                                                                 │   ApiQuestionSource (token + questions, │
                                                                 │   every call >= 5 s after the last one) │
                                                                 │   on any failure ─► FileQuestionSource  │
                                                                 │   (10 random questions from the file)   │
                                                                 │ never touches the engine or sessions    │
                                                                 └─────────────────────────────────────────┘
```

The hand-off is the same pattern as console commands: a `ConcurrentLinkedQueue`
plus `selector.wakeup()`. There is at most one load at a time. All waiting,
including the 5 s gap between API calls, happens on the loader thread.

### One API load (`ApiQuestionSource`)

```
 no token yet? ── GET /api_token.php?command=request ── ok ─► keep token (memory only, never logged)
                                                      └ fail ─► log, continue without a token
 GET /api.php?amount=10&category=18&type=multiple&encode=url3986[&token=…]
   response_code 0 ─► decode, shuffle answers, return 10 questions
   response_code 3 (token not found) ─► new token, ask once more
   response_code 4 (token empty) ─► GET /api_token.php?command=reset&token=…, ask once more
   response_code 1 while using a token ─► treated like 4 (see risk 6)
   anything else, or still failing after 2 question requests ─► error ─► local file
```

Every HTTP call (question, token request, token reset) starts at least 5 s
after the previous one. One load makes at most 4 calls: token request, question,
token request or reset, question. Recovery happens on a later load: a missing
token is requested again, and an empty token is reset again.

Every call uses `HttpURLConnection` with 5 s connect and read timeouts, which
is the URL-connection concept for the report. Replies must be HTTP 200 JSON with
a `response_code`. Text is percent-decoded as UTF-8 (a literal `+` stays `+`),
and `|`, CR and LF are replaced so the protocol cannot break. The correct answer
and the 3 incorrect answers are shuffled into A–D with an injected `Random`.

## Limited question pool

- **API:** one category, and only multiple-choice questions. After enough games
  in one run, the token has seen every question, so the API answers code 4. The
  server resets the token, and earlier questions can come back. We did not count
  the category's questions; that would take an extra API call.
- **Local file:** 47 questions, 10 per game, chosen at random. There is no memory
  between games, so two games in a row can share a few questions.
- **Content:** API questions are community-written and only "computers" in a
  broad sense. The real run below included history ("Electron computer … 1983"),
  video standards (PAL Hz), quantum computing and one typo ("delevoped").
  Local questions were written for this course and need a fact-check
  (list in the hand-over notes).

## Files changed, by owning member

| Member | File | Change |
|---|---|---|
| 3 (game) | `game/QuestionSource.java` | **New.** Interface: `load()`, `describe()`, `cancel()` |
| 3 | `game/ApiQuestionSource.java` | **New.** HTTP + Gson + decoding + shuffling, category 18, session token, 5 s spacing for all calls |
| 3 | `game/FileQuestionSource.java` | **New.** Reuses `QuestionLoader`; 10 random questions per load; default file lookup moved here from `QuizServer.loadQuestions` |
| 3 | `game/FallbackQuestionSource.java` | **New.** Tries the API, then the file |
| 3 | `game/GameEngine.java`, `game/QuizGameEngine.java` | `setQuestions(list)`, LOBBY only |
| 3 | `resources/questions.txt` | **Replaced.** 47 IT questions |
| 3 | `game/ConsoleDemo.java` | Built-in fallback questions are now IT questions |
| 3 | `test/.../game/*` (7 new files + sample JSON) | API parsing, tokens, fallback, file selection, bundled-file checks |
| 1 (server) | `server/QuizServer.java` | Loader thread (startup load included), result queue, delayed start, options, shutdown |
| 1 | `test/.../server/QuizServerQuestionLoadingTest.java` | **New.** 20 tests |
| 1 (integration) | `pom.xml` | Adds Gson |
| all | `README.md`, this file | Docs and credit |
| 2, 4, 5 | — | **No changes** (protocol, sessions and client untouched) |

The original tests were not deleted or weakened. Two assertions in our own new
tests changed because the behaviour changed:
- `ApiQuestionSourceTest` now expects `DEFAULT_URL` to include `category=18`.
- `QuizServerQuestionLoadingTest.twoConsecutiveGamesGetDifferentSets` now
  expects the startup load on the loader thread, not the constructing thread.

## New dependency

`com.google.code.gson:gson:2.11.0`: Apache License 2.0, about 290 KB, from
Maven Central. Only `ApiQuestionSource` uses it.

- Maven users notice nothing.
- The README's **"Without Maven"** commands need `gson-2.11.0.jar` on the
  class path (the README shows how).

## Risks and limitations

1. **First set takes at least 5 s.** The token request and the question request
   must be 5 s apart. The real run took 6.1 s. Players can join meanwhile, and a
   start request made in that window waits. Without internet, each call fails
   quickly, or at worst after its 5 s connect timeout. Either way there is still
   a 5 s gap before the next call. **For the live demo, consider `--offline`** so
   timing is predictable.
2. **Waiting players see nothing.** While a set loads, clients get no message,
   because the protocol is unchanged. A normal load takes about 5–10 s. The worst
   case, with 4 calls that each hit their timeouts, is around a minute. Only the
   server console explains the delay.
3. **If both the API and the file fail,** the lobby just waits. The server logs
   `!! NO QUESTIONS AVAILABLE` and retries on the next `start`, or when a new
   lobby countdown ends (one retry per countdown, never a tight loop).
4. **Rate limit.** The API allows one request per 5 s per IP. All our calls are
   at least 5 s apart. Several servers on one IP (a lab) can still get
   `response_code 5`; then we use the file, without retrying.
5. **Token lifetime.** Open Trivia Database tokens expire after about 6 hours
   unused. Code 3 handles that with a new token. The token is lost when the
   server stops (memory only), so a new run can repeat questions from an old run.
6. **Assumption: code 1 with a token means "pool used up".** Without a token,
   category 18 has far more than 10 questions, so code 1 should only appear
   when the token has seen almost everything. We reset the token then. If the
   API reports code 1 for another reason, one load costs two extra calls and
   then uses the file.
7. **Hidden JDK retry.** `HttpURLConnection` may silently resend a GET once if a
   connection breaks mid-request (not on timeout). In that rare case a call
   could reach the API twice.
8. **Long API text.** Local questions are checked to be at most 70 characters
   (options at most 30). API questions are not shortened, and the real run
   included 106- and 108-character questions. The client wraps text, but **the
   JavaFX layout has not been checked with long text** (Member 5).
9. **Partial or odd sets.** Malformed API items are skipped, so a game may have
   fewer than 10 questions. An unknown difficulty gets 12 s.
10. **Ids from the file repeat between games** (`it01` …). Stale answers from an
    old game are still blocked, because the reset un-joins old connections.
11. **Licence.** Open Trivia Database content is CC BY-SA 4.0. The README
    credits it. **If the report or slides show API questions, credit them there
    too.**
12. **Shutdown.** `quit` interrupts the loader (also during the 5 s wait),
    closes an in-flight HTTP connection, and waits at most 2 s. The loader is a
    daemon thread.
13. **Privacy.** Calls send only the query string and the token, with a generic
    `User-Agent: BrainBrawl-quiz-server`. The token is never written to disk or
    logs. No player data leaves the server.
14. **Build time.** Server loading tests add about 28 s to `mvn test`.

## Testing

- `mvn clean test`: **173 tests, 0 failures**. No test needs the internet:
  HTTP uses a local `com.sun.net.httpserver` server with scripted replies and a
  fake clock, and the server tests use a scripted fake source.
- Coverage includes:
  - parsing and percent-decoding (non-ASCII, `+`, bad escapes), pipe and line-break removal
  - answer shuffling and ids
  - every fallback case, timeout, and command options
  - `category=18` on the wire
  - token request and reuse; codes 3, 4 and 1, with their attempt bounds and later recovery
  - token request or reset failure, then fetching without a token; the token never logged
  - 5 s spacing across all calls
  - 10-of-N random selection, and fewer-than-10 files
  - shape checks on the bundled file
  - start requests and joins during the startup load; clean shutdown during it
- One manual run against the real API (one load: token request, 3.1 s wait,
  question request) returned 10 decoded IT questions in 6.1 s.

## Decisions needed from the team

1. Accept the Gson dependency?
2. Keep the API as the default, or make `--offline` the default for the demo?
3. Should the client show a "loading questions…" state? That would be a
   protocol change (Members 2 and 5).
4. Fact-check the 47 local questions before merging.
