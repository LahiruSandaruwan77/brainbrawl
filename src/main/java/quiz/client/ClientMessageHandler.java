package quiz.client;

import quiz.common.Message;
import quiz.common.Protocol;

import java.util.function.Consumer;

public class ClientMessageHandler {

    private final Consumer<String[]> onWelcome;
    private final Consumer<String[]> onQuestion;
    private final Consumer<String[]> onResult;
    private final Consumer<String[]> onScores;
    private final Consumer<String[]> onEnd;
    private final Consumer<String> onError;

    public ClientMessageHandler(
            Consumer<String[]> onWelcome,
            Consumer<String[]> onQuestion,
            Consumer<String[]> onResult,
            Consumer<String[]> onScores,
            Consumer<String[]> onEnd,
            Consumer<String> onError) {

        this.onWelcome = onWelcome;
        this.onQuestion = onQuestion;
        this.onResult = onResult;
        this.onScores = onScores;
        this.onEnd = onEnd;
        this.onError = onError;
    }

    public void handle(String message) {

        if (message == null || message.isBlank()) {
            return;
        }

        Message decoded = Message.decode(message);
        String[] fields = decoded.getFields();
        // GUI callbacks expect the message type at index zero.
        String[] parts = new String[fields.length + 1];
        parts[0] = decoded.getType();
        System.arraycopy(fields, 0, parts, 1, fields.length);

        switch (decoded.getType()) {

            case Protocol.WELCOME:
                dispatch(parts, 2, onWelcome);
                break;

            case Protocol.QUESTION:
                dispatch(parts, 8, onQuestion);
                break;

            case Protocol.RESULT:
                dispatch(parts, 3, onResult);
                break;

            case Protocol.SCORES:
                dispatch(parts, 2, onScores);
                break;

            case Protocol.END:
                dispatch(parts, 2, onEnd);
                break;

            case Protocol.ERROR:
                onError.accept(
                    parts.length > 1
                        ? parts[1]
                        : "Server error"
                );
                break;

            default:
                onError.accept(
                    "Unknown message: " + message
                );
        }
    }

    private void dispatch(
            String[] parts,
            int expectedLength,
            Consumer<String[]> handler) {

        if (parts.length != expectedLength) {
            onError.accept(
                "Invalid message format: " + parts[0]
            );
            return;
        }

        handler.accept(parts);
    }
}
