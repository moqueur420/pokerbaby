package io.pokerbaby.agents;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.random.RandomGenerator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies the exact order, bounds and count of random calls in one decision. */
final class ScriptedRandom implements RandomGenerator {
    private record Draw(String method, Number result) {
    }

    private final Queue<Draw> draws = new ArrayDeque<>();

    ScriptedRandom index(int bound, int result) {
        assertTrue(result >= 0 && result < bound);
        draws.add(new Draw("nextInt(" + bound + ")", result));
        return this;
    }

    ScriptedRandom amount(long origin, long bound, long result) {
        assertTrue(result >= origin && result < bound);
        draws.add(new Draw("nextLong(" + origin + ", " + bound + ")", result));
        return this;
    }

    ScriptedRandom roll(double result) {
        assertTrue(result >= 0 && result < 1);
        draws.add(new Draw("nextDouble()", result));
        return this;
    }

    void verifyConsumed() {
        assertTrue(draws.isEmpty(), () -> "Missing draws: " + draws);
    }

    private Number take(String method) {
        assertTrue(!draws.isEmpty(), () -> "Unexpected " + method);
        Draw next = draws.remove();
        assertEquals(next.method(), method);
        return next.result();
    }

    @Override
    public int nextInt(int bound) {
        return take("nextInt(" + bound + ")").intValue();
    }

    @Override
    public long nextLong(long origin, long bound) {
        return take("nextLong(" + origin + ", " + bound + ")").longValue();
    }

    @Override
    public double nextDouble() {
        return take("nextDouble()").doubleValue();
    }

    @Override
    public long nextLong() {
        throw new AssertionError("Unexpected nextLong()");
    }
}
