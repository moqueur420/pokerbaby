package io.pokerbaby.engine;

import java.util.List;
import java.util.Objects;

/**
 * Immutable five-card result. Natural ordering compares strength only.
 * Equality also includes the physical cards used for the combination.
 */
public final class HandRank implements Comparable<HandRank> {
    private final HandCategory category;
    private final List<Card> cards;
    private final int comparisonKey;

    /** Only the evaluator can supply a validated five-to-seven-card mask. */
    static HandRank evaluated(long mask) {
        return new HandRank(mask, HandValues.score(mask));
    }

    private HandRank(long mask, int key) {
        category = HandValues.category(key);
        cards = HandValues.bestCards(mask, key);
        comparisonKey = key;
    }

    /**
     * Validates strength against the supplied five cards and canonicalizes their order.
     * @param category non-null declared category
     * @param cards five distinct non-null cards
     * @param comparisonKey exact strength of these cards
     * @throws IllegalArgumentException if category or key contradict the cards
     */
    public HandRank(HandCategory category, List<Card> cards, int comparisonKey) {
        this(verify(category, cards, comparisonKey), comparisonKey);
    }

    private static long verify(HandCategory category, List<Card> cards, int comparisonKey) {
        Objects.requireNonNull(category, "category");
        long mask = HandValues.mask(cards, 5, 5);
        int actual = HandValues.score(mask);
        if (comparisonKey != actual || category != HandValues.category(actual)) {
            throw new IllegalArgumentException("Hand category or comparison key contradicts the five cards");
        }
        return mask;
    }

    /**
     * Returns the category of the best five cards.
     * @return category of the best five cards
     */
    public HandCategory category() {
        return category;
    }

    /**
     * Returns the canonical immutable best five cards.
     * @return canonical immutable best five cards
     */
    public List<Card> cards() {
        return cards;
    }

    /**
     * Returns the strength including tie breakers.
     * @return strength including tie breakers
     */
    public int comparisonKey() {
        return comparisonKey;
    }

    /** {@inheritDoc} */
    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof HandRank rank && comparisonKey == rank.comparisonKey
                && category == rank.category && cards.equals(rank.cards);
    }

    /** {@inheritDoc} */
    @Override
    public int hashCode() {
        return (category.hashCode() * 31 + cards.hashCode()) * 31 + comparisonKey;
    }

    /** {@inheritDoc} */
    @Override
    public String toString() {
        return "HandRank[category=" + category + ", cards=" + cards + ", comparisonKey=" + comparisonKey + "]";
    }

    /**
     * Compares poker strength, ignoring suits and card identities.
     * @param other non-null result
     * @return a positive number if this hand wins, zero on a tie, otherwise negative
     */
    @Override
    public int compareTo(HandRank other) {
        return Integer.compare(comparisonKey, Objects.requireNonNull(other, "other").comparisonKey);
    }
}
