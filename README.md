# BrainBrawl

A real-time multiplayer quiz battle game built with **Java NIO** (non-blocking `Selector`, `ServerSocketChannel`, `SocketChannel`) and a **JavaFX** client.
Developed for IN3111 Network Programming, Assignment 02.

## How it works
- One server handles many players on a single thread using a `Selector`.
- Players join, receive each question at the same time, answer against a timer, and a live leaderboard is broadcast after every round.
- Every game gets a new question set: 10 questions from the [Open Trivia Database](https://opentdb.com),
  or the local question file (shuffled) when the API is unavailable.

## Package layout and ownership

```
src/main/java/quiz/
├── common/   Message.java, Protocol.java            -> Member 2
├── server/   QuizServer.java (Selector loop)        -> Member 1
│             ClientSession.java                     -> Member 4
├── game/     GameEngine.java, Question.java,
│             QuestionLoader.java, QuestionSource.java,
│             ApiQuestionSource.java, FileQuestionSource.java,
│             FallbackQuestionSource.java            -> Member 3
└── client/   QuizClient.java, GUI classes           -> Member 5
```

| Member | Owns | Network concept demoed (2 min) | Also responsible for |
|---|---|---|---|
| 1 | Server core | `Selector`, `ServerSocketChannel`, non-blocking accept/read | Integration lead, merges to `main` |
| 2 | Protocol and framing | `ByteBuffer` flip/compact, partial reads, newline framing | Protocol spec in report |
| 3 | Game engine | Question loading, timer, scoring, state machine | Test question set, testing section |
| 4 | Broadcast and sessions | `OP_WRITE`, per-client write queues, disconnect handling | Leaderboard logic, reliability testing |
| 5 | Client and GUI | Client `SocketChannel`, `InetSocketAddress`, network/UI threading | Demo script, screenshots, report formatting |

Member names: _fill in_

## Protocol

BrainBrawl exchanges UTF-8 text over TCP on port 5050 by default. A pipe
(`|`) separates the case-sensitive message type from its fields and separates
adjacent fields. Both endpoints send one LF (`\n`) after each message. The
server also accepts CRLF (`\r\n`). Fields use an unescaped format, so pipes
and line endings are reserved.

| Direction | Message | Meaning |
|---|---|---|
| Client → server | `JOIN\|name` | Request to join the lobby with a username. |
| Server → client | `WELCOME\|name` | Confirm the accepted username. |
| Server → client | `QUESTION\|questionId\|text\|optionA\|optionB\|optionC\|optionD\|seconds` | Send the question, four choices, and the time limit in seconds. |
| Client → server | `ANSWER\|questionId\|choice` | Submit a choice letter from `A` to `D` for that question. |
| Server → client | `RESULT\|questionId\|correctChoice` | Reveal the correct choice letter. |
| Server → client | `SCORES\|name:points,name:points,...` | Send the ranked leaderboard in a single field. Commas separate entries and a colon separates each name from its points. |
| Server → client | `END\|winner` | Announce the winner by username. |
| Server → client | `ERROR\|reason` | Explain a rejected request, such as an unknown command or an invalid join. |

The server accepts up to 4,096 bytes per inbound frame, including the line
ending. It disconnects a client whose buffer fills without an LF and ignores
blank lines. TCP can deliver a frame in several reads or several frames in one
read. The server keeps incomplete bytes until the next read and dispatches only
complete frames. See the [Member 2 protocol notes](docs/member2-report-notes.md)
for the framing example and [test results](docs/member2-test-results.md) for the
verification record.

## Build and run
Requires JDK 17+ and Maven. Run everything from the project root.

```
mvn clean test                      # build + run unit and integration tests

mvn compile exec:java               # start the server on port 5050 (API questions, file fallback)
mvn compile exec:java -Dexec.args="6000"                    # another port
mvn compile exec:java -Dexec.args="--offline"               # skip the API, local file only
mvn compile exec:java -Dexec.args="6000 my-questions.txt"   # that file only (no API)

mvn javafx:run                      # start a JavaFX client (one per player)
```

Server arguments are `[port] [questionsFile] [--offline]`, in any order.

**Where questions come from.** The server loads a question set at startup and
another one after every game, so each game gets a new set:

| Arguments | Source |
|---|---|
| none (default) | [Open Trivia Database](https://opentdb.com): 10 multiple-choice questions over HTTPS. On a network error, timeout, bad HTTP status, nonzero `response_code`, malformed JSON or empty result, it logs the reason and uses the local file lookup below. |
| `--offline` | Local file lookup only: `src/main/resources/questions.txt`, otherwise `questions.txt` on the classpath. |
| a file path | That file only. |

The local file is shuffled on every load. API questions get time limits by
difficulty (easy 10 s, medium 12 s, hard 15 s) and ids `api1`, `api2`, …
that are never reused while the server runs. The server makes at most one API
request per load, and starts two requests at least 5 s apart (the API's
limit). Loads after startup run on a background thread (`question-loader`), so
the Selector loop never waits for the network. If both the API and the file
fail, the server keeps running and tries again on the next start request.
See [docs/api-questions-proposal.md](docs/api-questions-proposal.md) for the design.

**Starting a game.** A 15 s lobby countdown (`QuizServer.LOBBY_WAIT_MS`) starts
when the second player joins (`QuizServer.MIN_PLAYERS`), and the game starts
automatically when it ends, so late players still have the full wait to join.
If players leave and fewer than 2 remain, the countdown is cancelled; a fresh
15 s countdown starts when 2 players are joined again.
If the next question set is still loading when the countdown ends (or `start`
is typed), the server logs it, keeps accepting players and starts the game as
soon as the set arrives, if the start conditions still hold. It never reuses
the previous game's set.
You can also type commands in the server console:

| Command  | Effect |
|---|---|
| `start`  | start the game now (needs at least 1 player) |
| `status` | print the game state, lobby and whether the next question set is ready |
| `quit`   | stop the server |

**After a game.** Once `END` has been sent, or if every player leaves mid-game,
the server resets to an empty lobby and new players can join the next game
without a restart. Old connections stay open but are no longer players, so they
receive nothing from the next game (the JavaFX client closes its own connection
after `END`).

**Without Maven** (server only, no JavaFX needed). The server needs the Gson jar
([gson-2.11.0.jar](https://repo1.maven.org/maven2/com/google/code/gson/gson/2.11.0/gson-2.11.0.jar);
after one Maven build it is also in `~/.m2/repository/com/google/code/gson/gson/2.11.0/`).
Use `;` instead of `:` in the class path on Windows:
```
javac -cp gson-2.11.0.jar -d out src/main/java/quiz/common/*.java src/main/java/quiz/game/*.java src/main/java/quiz/server/*.java
java -cp out:gson-2.11.0.jar quiz.server.QuizServer
```
A quick manual test without the GUI: `ncat localhost 5050` (or `telnet`), then type `JOIN|alice`.

## Credits

Online trivia questions come from the [Open Trivia Database](https://opentdb.com),
licensed under [Creative Commons Attribution-ShareAlike 4.0 International (CC BY-SA 4.0)](https://creativecommons.org/licenses/by-sa/4.0/).
Questions are shown as provided. The server only decodes them and replaces `|`,
CR and LF, which the protocol reserves. JSON parsing uses
[Gson](https://github.com/google/gson) (Apache License 2.0).

## Git workflow
- `main` is protected by convention: only Member 1 merges.
- Each member works on a branch: `member1-server`, `member2-protocol`, and so on. Open a pull request when a piece works.
