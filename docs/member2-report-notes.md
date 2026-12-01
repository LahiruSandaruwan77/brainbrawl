# Member 2 report notes

## Responsibilities

Member 2 designed the text protocol, implemented the shared message codec and newline frame reader, and integrated them into the server and client. The work focused on Java NIO buffer management, partial TCP reads, and protocol verification through unit tests, loopback tests, and a manual multiplayer session.

## Protocol specification

BrainBrawl uses TCP with server port 5050 by default. Each connection carries an ordered stream of bytes. A socket read can return part of a message, several messages, or a mixture of complete and incomplete messages. The application therefore defines its own message boundaries.

Messages use UTF-8. The first part of each line is the case-sensitive message type. Pipes separate fields, and an LF byte ends the frame. Both endpoints emit LF. The server also accepts CRLF by removing the optional CR immediately before LF. The following examples show the message text before the line ending.

| Type | Direction | Format | Purpose | Example |
|---|---|---|---|---|
| JOIN | Client → server | `JOIN\|name` | Request entry to the lobby with a username. | `JOIN\|Alice` |
| WELCOME | Server → client | `WELCOME\|name` | Confirm the accepted username. | `WELCOME\|Alice` |
| QUESTION | Server → client | `QUESTION\|questionId\|text\|optionA\|optionB\|optionC\|optionD\|seconds` | Send a question identifier, prompt, four choices, and the time limit in seconds. | `QUESTION\|q1\|2 + 2 = ?\|3\|4\|5\|6\|15` |
| ANSWER | Client → server | `ANSWER\|questionId\|choice` | Submit an uppercase choice letter from A to D for the identified question. | `ANSWER\|q1\|B` |
| RESULT | Server → client | `RESULT\|questionId\|correctChoice` | Reveal the correct choice letter for the round. | `RESULT\|q1\|B` |
| SCORES | Server → client | `SCORES\|name:points,name:points,...` | Send the ranked leaderboard in one field. A comma separates entries, and a colon separates a name from its points. | `SCORES\|Alice:900,bob:0` |
| END | Server → client | `END\|winner` | Announce the winner after the final round. | `END\|Alice` |
| ERROR | Server → client | `ERROR\|reason` | Report a rejected request or an unknown command. | `ERROR\|name taken` |

After joining, a player receives each question and can submit an answer before the deadline. The server broadcasts the result and scores after each round and the winner after the final round. The format provides no escaping for pipes or line endings. The server strips surrounding whitespace from usernames. It rejects empty names, names longer than 20 UTF-16 code units as measured by Java's `String.length()`, and names containing pipes, commas, colons, or ISO control characters.

## Shared implementation

[`Message.java`](../src/main/java/quiz/common/Message.java) stores a type and its fields. `encode()` joins them using the pipe delimiter and appends one LF. `decode()` accepts one line with an optional LF or CRLF, separates the type from the fields, and preserves empty fields, trailing empty fields, and field whitespace. It leaves command-specific validation to the caller.

[`Protocol.java`](../src/main/java/quiz/common/Protocol.java) defines the default port, the separators, and the message types. Its `readFrames(ByteBuffer)` method accepts a buffer in write mode and returns complete frames as strings in arrival order. It scans bytes for LF and decodes UTF-8 only after a complete frame is available. A multibyte character split across socket reads can therefore be reconstructed before decoding. The method depends only on the buffer and can be tested directly.

## Buffer state and partial reads

The **capacity** is the total space allocated to the buffer. The **position** is the index of the next byte to write or read. The **limit** is the first index that the current operation cannot access. At the start, a new buffer has position zero and limit equal to capacity. A socket read appends bytes and advances the position.

`flip()` moves the limit to the old position and resets the position to zero. The reader can then scan just the bytes that have arrived. Consuming a frame advances the position past its LF. If the buffer ends with an unfinished frame, the position stays at the start of that frame. `compact()` moves the remaining bytes to the front, places the position immediately after them, and restores the limit to capacity. The next read appends to the unfinished frame. When all bytes were consumed, the position returns to zero.

### Worked example

The following example uses a 16-byte buffer. The name `José` ends with the two UTF-8 bytes `C3 A9` for `é`. The first read contains a complete blank frame and only the first byte of that character.

| Step | Bytes or action | Position | Limit |
|---|---|---:|---:|
| First socket read | LF, the ASCII bytes for `JOIN\|Jos`, then `C3` | 10 | 16 |
| `flip()` | Prepare the 10 received bytes for scanning | 0 | 10 |
| Extract the first frame | Consume LF and return an empty string | 1 | 10 |
| `compact()` | Save the nine unfinished bytes, including `C3` | 9 | 16 |
| Second socket read | Append `A9` and LF | 11 | 16 |
| `flip()` and extract | Read 11 bytes including LF and return `JOIN\|José` | 11 | 11 |
| `compact()` | Restore the empty buffer to write mode | 0 | 16 |

The server ignores the blank frame and processes the JOIN once it is complete. When multiple LFs arrive in a single read, the same scan extracts each complete frame before compacting any trailing bytes.

## Server and client integration

[`QuizServer`](../src/main/java/quiz/server/QuizServer.java) reads from a non-blocking socket into the session buffer, calls `Protocol.readFrames()`, and decodes each nonblank frame using `Message.decode()`. It dispatches JOIN and ANSWER on the selector thread and stops dispatching if the channel closes. Outbound messages are encoded with `Message.encode()` and handed to the existing session write queue.

[`ClientConnection`](../src/main/java/quiz/client/ClientConnection.java) uses a blocking socket channel. Its background reader uses a UTF-8 `BufferedReader` to assemble response lines. Outbound strings pass through the shared codec so the encoder supplies one LF, and the connection writes the UTF-8 bytes. [`ClientMessageHandler`](../src/main/java/quiz/client/ClientMessageHandler.java) decodes server messages and returns the array format the JavaFX callbacks expect, with the message type at index zero.

## Errors and frame limits

The server sends `ERROR|reason` for unknown commands and for request validation failures such as malformed JOIN or ANSWER messages. An ANSWER before a successful JOIN receives `ERROR|join first`. Blank input and repeated JOINs on an already joined connection are ignored. On EOF, the server disconnects the session and any unfinished frame goes unprocessed.

The server allocates 4,096 bytes per inbound buffer. A complete frame can occupy all 4,096 bytes, including its line ending. This allows up to 4,095 bytes of message text with LF, or 4,094 with CRLF. If the buffer is still full after framing and compaction, it contains an unfinished frame that cannot fit its terminator. The server disconnects that client.

## Verification and manual results

JUnit tests control the exact bytes supplied to the codec and frame reader. Loopback tests exercise the server and client over real sockets without assuming a particular division of TCP reads. The full Maven suite increased from 40 to 69 passing tests, with zero failures, errors, or skips in both runs. The two-client server test verified JOIN through END and confirmed identical RESULT, SCORES, and END messages for both peers. [Test results](member2-test-results.md)

In the reported Windows manual session, one server on port 5050 loaded ten questions and accepted two JavaFX clients, `keshani` and `Alice`. Both showed the same questions, synchronized countdowns, individual score updates, and the same final leaderboard. Alice won with 3,527 points and keshani finished with 3,407 points. Both clients returned to the home screen.

## Limitations and conclusion

The wire format relies on reserved separators, so arbitrary text containing pipes or line endings cannot be included as a single field. The 4,096-byte inbound limit applies to the server. The JavaFX client relies on `BufferedReader.readLine()`, which can also recognize bare CR or return a final unterminated line at EOF. The manual session demonstrates behavior on one Windows setup, and the loopback tests verify protocol behavior under the byte and socket conditions covered by the suite.

The shared codec keeps message formatting consistent across endpoints. Byte-level framing on the server preserves incomplete data between reads and allows each client connection to be handled independently.
