package io.pokerbaby.engine;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.random.RandomGenerator;

/**
 * Immutable card order and draw position. Drawing leaves the original deck valid.
 * A deck may be partial or empty; starting a hand requires nine remaining cards.
 */
public final class Deck {
    private static final Deck STANDARD = new Deck(Cards.STANDARD, 0, Cards.FULL_MASK);
    @FunctionalInterface
    private interface Source {
        int nextInt();
    }

    // One instance per seeded shuffle. The 48-bit Random recurrence needs no
    // synchronization here. Caller-supplied sources always use their own nextInt().
    private static final class SeededSource implements Source {
        private static final long MULTIPLIER = 0x5DEECE66DL;
        private static final long MASK = (1L << 48) - 1;
        private long state;

        SeededSource(long seed) {
            state = (seed ^ MULTIPLIER) & MASK;
        }

        @Override
        public int nextInt() {
            state = (state * MULTIPLIER + 11) & MASK;
            return (int) (state >>> 16);
        }
    }

    private final long remainingMask;
    private final List<Card> cards;
    private final int position;

    private Deck(List<Card> cards, int position, long remainingMask) {
        this.remainingMask = remainingMask;
        this.cards = cards;
        this.position = position;
    }

    /**
     * Creates a deck in the supplied dealing order.
     * @param cards distinct non-null cards, possibly an empty or partial deck
     * @return a deck positioned before its first card
     * @throws IllegalArgumentException if a card is repeated
     */
    public static Deck ordered(List<Card> cards) {
        List<Card> copy = List.copyOf(cards);
        return new Deck(copy, 0, Checks.disjointCards(copy));
    }

    /**
     * Creates all 52 cards: clubs, diamonds, hearts, spades; 2 through ace in each suit.
     * @return the canonical unshuffled deck
     */
    public static Deck standard() {
        return STANDARD;
    }

    /**
     * Shuffles the canonical deck using reverse Fisher-Yates and the {@link Random} seed sequence.
     * The same seed always produces the same order; use the source overload for live games.
     * @param seed explicit deterministic seed
     * @return the shuffled deck
     */
    public static Deck shuffled(long seed) {
        return STANDARD.shuffle(new SeededSource(seed));
    }

    /**
     * Shuffles the canonical deck using reverse Fisher-Yates and unbiased indices.
     * Uniform raw integers are read through {@link RandomGenerator#nextInt()}.
     * Rejection sampling is performed by the deck; the source is never retained.
     * @param random caller-owned source; a secure source can be supplied by a server
     * @return the shuffled deck
     */
    public static Deck shuffled(RandomGenerator random) {
        return STANDARD.shuffle(random::nextInt);
    }

    /**
     * Shuffles a supplied full or partial deck using an explicit seed.
     * @param cards distinct non-null cards in their initial order
     * @param seed deterministic seed for {@link Random}
     * @return a shuffled deck positioned before its first card
     * @throws IllegalArgumentException if a card is repeated
     */
    public static Deck shuffled(List<Card> cards, long seed) {
        return ordered(cards).shuffle(new SeededSource(seed));
    }

    /**
     * Shuffles a supplied full or partial deck using reverse Fisher-Yates.
     * For each position, an unbiased index is drawn from zero through that position.
     * Inputs are copied and the source is consumed but not retained.
     * @param cards distinct non-null cards, possibly empty
     * @param random caller-owned source of uniform raw integers
     * @return a shuffled deck positioned before its first card
     * @throws IllegalArgumentException if a card is repeated
     */
    public static Deck shuffled(List<Card> cards, RandomGenerator random) {
        return ordered(cards).shuffle(random::nextInt);
    }

    private Deck shuffle(Source random) {
        Card[] order = cards.toArray(Card[]::new);
        for (int index = order.length - 1; index > 0; index--) {
            int target = randomIndex(random, index + 1);
            Card temporary = order[index];
            order[index] = order[target];
            order[target] = temporary;
        }
        return new Deck(Collections.unmodifiableList(Arrays.asList(order)), 0, remainingMask);
    }

    private static int randomIndex(Source random, int bound) {
        int sample = random.nextInt() >>> 1;
        if ((bound & (bound - 1)) == 0) {
            // Equal-size buckets cover the whole range. Using high bits also
            // preserves the existing java.util.Random seeded shuffle vectors.
            return (int) ((bound * (long) sample) >>> 31);
        }
        // Reject the final incomplete bucket if its upper end exceeds 2^31 - 1.
        int offset = sample % bound;
        while ((long) sample - offset + bound > (1L << 31)) {
            sample = random.nextInt() >>> 1;
            offset = sample % bound;
        }
        return offset;
    }

    long remainingMask() {
        return remainingMask;
    }

    /**
     * Returns the complete stored order.
     * @return the immutable original card order, including already drawn cards
     */
    public List<Card> cards() {
        return cards;
    }

    /**
     * Returns the current draw cursor.
     * @return the zero-based position of the next card
     */
    public int position() {
        return position;
    }

    /**
     * Counts the cards available for future draws.
     * @return the number of undrawn cards
     */
    public int remaining() {
        return cards.size() - position;
    }

    /**
     * Returns cards that have not been drawn.
     * @return the immutable sequence of undrawn cards
     */
    public List<Card> remainingCards() {
        return cards.subList(position, cards.size());
    }

    /**
     * Checks that a consumer can deal the requested number of cards.
     * @param count required number of remaining cards, zero or greater
     * @throws IllegalArgumentException if count is negative or exceeds the remainder
     */
    public void requireRemaining(int count) {
        if (count < 0 || count > remaining()) {
            throw new IllegalArgumentException("Not enough cards for requested count: " + count);
        }
    }

    /**
     * Deals the next card and returns the advanced deck without modifying this one.
     * @return the card and new deck
     * @throws IllegalStateException if the deck is exhausted
     */
    public Draw draw() {
        if (remaining() == 0) {
            throw new IllegalStateException("The deck is exhausted");
        }
        Card card = cards.get(position);
        return new Draw(card, new Deck(cards, position + 1, remainingMask & ~Cards.bit(card)));
    }

    /** {@inheritDoc} */
    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof Deck deck
                && position == deck.position && cards.equals(deck.cards);
    }

    /** {@inheritDoc} */
    @Override
    public int hashCode() {
        return Objects.hash(cards, position);
    }

    /** @return the draw position and remaining card count */
    @Override
    public String toString() {
        return "Deck[position=" + position + ", remaining=" + remaining() + "]";
    }

    /**
     * Result of one immutable draw operation.
     * @param card dealt card
     * @param deck deck positioned after that card
     */
    public record Draw(Card card, Deck deck) {
        /**
         * Creates a draw result.
         * @param card non-null dealt card
         * @param deck non-null advanced deck
         */
        public Draw {
            Objects.requireNonNull(card, "card");
            Objects.requireNonNull(deck, "deck");
        }
    }
}
