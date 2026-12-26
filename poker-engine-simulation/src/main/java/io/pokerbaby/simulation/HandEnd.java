package io.pokerbaby.simulation;

import io.pokerbaby.engine.HandResult;
import io.pokerbaby.engine.SeatChips;

/**
 * A single terminal reward for both logical players, including hands without decisions.
 * @param unit zero-based independent unit
 * @param leg side of a pair, zero otherwise
 * @param handIndex zero-based hand within a match, zero otherwise
 * @param seatA seat occupied by player A for this hand
 * @param initialStacks chips by seat before blinds
 * @param finalStacks chips by seat after settlement
 * @param bigBlind exact denominator of the reward in big blinds
 */
public record HandEnd(long unit, int leg, long handIndex, int seatA,
                      SeatChips initialStacks, SeatChips finalStacks, long bigBlind) {
    static HandEnd of(long unit, int leg, long hand, HandResult result) {
        return new HandEnd(unit, leg, hand, leg, result.header().startingStacks(), result.finalStacks(),
                result.header().config().bigBlind());
    }

    /**
     * Identifies the second player after any seat swap.
     * @return seat of B
     */
    public int seatB() {
        return 1 - seatA;
    }

    /**
     * Computes the exact terminal result for A.
     * @return change in chips
     */
    public long netA() {
        return finalStacks.get(seatA) - initialStacks.get(seatA);
    }

    /**
     * Computes the exact terminal result for B.
     * @return change in chips
     */
    public long netB() {
        return finalStacks.get(seatB()) - initialStacks.get(seatB());
    }

    /**
     * Indicates an episode boundary.
     * @return true for every hand end
     */
    public boolean complete() {
        return true;
    }

    /**
     * Converts the exact change for A without integer rounding.
     * @return terminal reward in big blinds
     */
    public double rewardA() {
        return (double) netA() / bigBlind;
    }

    /**
     * Converts the exact change for B without integer rounding.
     * @return terminal reward in big blinds
     */
    public double rewardB() {
        return (double) netB() / bigBlind;
    }
}
