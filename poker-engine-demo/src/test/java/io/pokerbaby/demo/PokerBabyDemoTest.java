package io.pokerbaby.demo;

import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.SeatChips;
import io.pokerbaby.engine.json.HandHistoryJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(Resources.SYSTEM_OUT)
@ResourceLock(Resources.SYSTEM_ERR)
class PokerBabyDemoTest {
    @Test
    void numericAndDefaultArgumentsKeepTheOriginalDemo() {
        var original = run();
        assertEquals(original, run("42"));
        assertEquals(original, run("42", "2"));
        assertEquals("", original.err());
        assertTrue(original.out().contains("Сыграно раздач: 2"));
        assertTrue(run("42", "10").out().contains("Сыграно раздач: 10"));
        assertTrue(run("42", "1000").out().contains("Сыграно раздач: 77"));
        assertThrows(IllegalArgumentException.class, () -> run("42", "0"));
    }

    @Test
    void agentsPrintOnlyCanonicalHistoriesToStdoutAndMatchOutcomeToStderr() {
        var match = run("agents", "42", "1000");
        assertEquals(match, run("agents", "42", "1000"));
        assertEquals("match-0 hands=16 stacks=[20000, 0] outcome=A", match.err().strip());
        assertTrue(match.out().endsWith("\n"));
        assertFalse(match.out().contains("\r"));
        var lines = match.out().lines().toList();
        assertEquals(16, lines.size());
        var stacks = SeatChips.of(10000, 10000);
        for (int h = 0; h < lines.size(); h++) {
            byte[] bytes = lines.get(h).getBytes(UTF_8);
            var history = HandHistoryJson.readCompleted(bytes);
            assertArrayEquals(bytes, HandHistoryJson.write(history));
            assertEquals("match-0-h" + (h + 1), history.header().meta().handId());
            assertEquals(h % 2, history.header().buttonSeat());
            assertEquals(stacks, history.header().startingStacks());
            stacks = HandReplayer.replay(history).lastSnapshot().stacks();
        }
        assertEquals(SeatChips.of(20000, 0), stacks);
        var limit = run("agents", "42", "1");
        assertEquals(lines.getFirst() + "\n", limit.out());
        assertEquals("match-0 hands=1 stacks=[9950, 10050] outcome=LIMIT", limit.err().strip());
        assertThrows(IllegalArgumentException.class, () -> run("agents", "42"));
        assertThrows(IllegalArgumentException.class, () -> run("agents", "42", "0"));
    }

    private record Console(String out, String err) {}

    private static Console run(String... args) {
        PrintStream stdout = System.out;
        PrintStream stderr = System.err;
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        try (var output = new PrintStream(out, true, UTF_8); var errors = new PrintStream(err, true, UTF_8)) {
            System.setOut(output);
            System.setErr(errors);
            PokerBabyDemo.main(args);
        } finally {
            System.setOut(stdout);
            System.setErr(stderr);
        }
        return new Console(out.toString(UTF_8), err.toString(UTF_8));
    }
}
