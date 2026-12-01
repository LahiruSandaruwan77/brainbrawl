# Member 2 test results

## Automated results

The baseline was recorded with `mvn test` before the shared codec was implemented. The final run used the same Maven test lifecycle after the protocol reliability tests were added. Both runs used a temporary Maven dependency cache because the default cache location was unwritable in the test environment.

| Run | Passed | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| Baseline | 40 | 0 | 0 | 0 |
| Final | 69 | 0 | 0 | 0 |

The net increase was **29 tests**. The final suite includes 12 codec cases, 13 framing tests, one client loopback test, and three additional server tests. The remaining 40 tests cover the original server, session, and game engine scenarios, with several existing protocol assertions strengthened.

## Unit and integration coverage

| Suite | Final count | Coverage |
|---|---:|---|
| `MessageTest` | 12 | All eight message types, exact encoded text and one LF, round trips, LF and CRLF on decode, empty and trailing fields, whitespace, Unicode, and the legacy null field array. |
| `ProtocolTest` | 13 | Frames across two or more reads, multiple frames, a complete frame with an unfinished tail, CRLF and split CRLF, split UTF-8, empty buffers and frames, the exact 4,096-byte boundary, a full unfinished frame, and buffer state after compaction. |
| `ClientProtocolTest` | 1 | A real loopback connection with raw byte checks for JOIN and ANSWER, exactly one LF, split and combined responses, callback arrays, ERROR, unknown message types, incorrect field counts, and reader shutdown after EOF. |
| `QuizServerTest` | 14 | Real loopback clients, split and combined writes, CRLF and split UTF-8, exact-size and oversized inbound frames, an unaffected second client, unfinished input at EOF, invalid commands, and a complete two-player quiz. |
| `ClientSessionTest` | 5 | Selector registration, queued writes, partial writes, queue limits, and cleanup. |
| `QuizGameEngineTest` | 24 | Lobby and game state, question loading, answer handling, scoring, ranking, and game completion. |

Buffer unit tests control the byte boundaries directly. The socket tests check responses, callback order, and connection behavior because TCP can combine or split application writes. The client loopback test exercises the production network classes without launching JavaFX.

In the automated two-player quiz, both clients received WELCOME and the same QUESTION after joining. Alice answered B and Bob answered C. Both received `RESULT|q1|B`, the same SCORES message with Alice above zero and Bob at zero, and `END|alice`.

## Manual multiplayer results on Windows

Member 2 reported a successful run with one server on port 5050 and two JavaFX clients. The server loaded ten questions. The connected players were `keshani` and `Alice`. Both clients received the same questions, displayed synchronized countdowns, showed their individual score updates, and displayed the same final leaderboard.

| Final rank | Player | Points |
|---|---|---:|
| 1 | Alice | 3,527 |
| 2 | keshani | 3,407 |

Both clients displayed Alice as the winner and successfully returned to the home screen. These observations record the manual session separately from the automated Maven results.
