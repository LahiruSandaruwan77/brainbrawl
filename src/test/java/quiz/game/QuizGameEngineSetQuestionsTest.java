package quiz.game;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link QuizGameEngine#setQuestions(List)}: only allowed in LOBBY. */
class QuizGameEngineSetQuestionsTest {

    private static Question q(String id) {
        return new Question(id, "Question " + id, List.of("A", "B", "C", "D"), 1, 10);
    }

    private final QuizGameEngineTest.FakeListener listener = new QuizGameEngineTest.FakeListener();
    private final QuizGameEngine engine = new QuizGameEngine(List.of(q("old1")), listener);

    @Test
    void newSetIsUsedByTheNextStart() {
        engine.setQuestions(List.of(q("new1"), q("new2")));
        engine.join("Alice");
        engine.tick(0); engine.start();
        assertEquals("new1", listener.ofType("QUESTION").get(0).getFields()[0]);
    }

    @Test
    void playersInTheLobbyStayJoined() {
        engine.join("Alice");
        engine.setQuestions(List.of(q("new1")));
        assertEquals(1, engine.getRanking().size());
    }

    @Test
    void refusedOutsideLobby() {
        engine.join("Alice");
        engine.tick(0); engine.start();                                  // QUESTION
        assertThrows(IllegalStateException.class, () -> engine.setQuestions(List.of(q("x"))));
        engine.tick(10_001);                                             // REVEAL
        assertThrows(IllegalStateException.class, () -> engine.setQuestions(List.of(q("x"))));
        engine.tick(13_100);                                             // FINISHED
        assertEquals(QuizGameEngine.State.FINISHED, engine.getState());
        assertThrows(IllegalStateException.class, () -> engine.setQuestions(List.of(q("x"))));

        engine.reset();                                                  // LOBBY again
        assertDoesNotThrow(() -> engine.setQuestions(List.of(q("x"))));
    }

    @Test
    void refusedSetDoesNotChangeTheRunningGame() {
        var e = new QuizGameEngine(List.of(q("a1"), q("a2")), listener);
        e.join("Alice");
        e.tick(0); e.start();
        assertThrows(IllegalStateException.class, () -> e.setQuestions(List.of(q("x"))));
        e.tick(10_001); e.tick(13_100);                                  // on to question 2
        assertEquals("a2", listener.ofType("QUESTION").get(1).getFields()[0]);
    }

    @Test
    void listIsCopied() {
        List<Question> mine = new ArrayList<>(List.of(q("c1")));
        engine.setQuestions(mine);
        mine.set(0, q("changed"));
        engine.join("Alice");
        engine.tick(0); engine.start();
        assertEquals("c1", listener.ofType("QUESTION").get(0).getFields()[0]);
    }

    @Test
    void nullIsRejected() {
        assertThrows(NullPointerException.class, () -> engine.setQuestions(null));
    }
}
