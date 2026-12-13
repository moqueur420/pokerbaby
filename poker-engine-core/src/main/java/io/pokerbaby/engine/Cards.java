package io.pokerbaby.engine;

import java.util.ArrayList;
import java.util.List;

/** Shared card values. Deck order is suit-major, mask order is rank-major. */
final class Cards {
    static final long FULL_MASK = (1L << 52) - 1;
    private static final List<Card> BY_BIT;
    static final List<Card> STANDARD;

    static {
        List<Card> bits = new ArrayList<>(52);
        for (Rank rank : Rank.values()) {
            for (Suit suit : Suit.values()) bits.add(new Card(rank, suit));
        }
        BY_BIT = List.copyOf(bits);
        List<Card> order = new ArrayList<>(52);
        for (Suit suit : Suit.values()) {
            for (Rank rank : Rank.values()) order.add(get(rank, suit));
        }
        STANDARD = List.copyOf(order);
    }

    private Cards() {}

    static Card get(Rank rank, Suit suit) {
        return BY_BIT.get(4 * rank.ordinal() + suit.ordinal());
    }

    static Card fromBit(long bit) {
        return BY_BIT.get(Long.numberOfTrailingZeros(bit));
    }

    static long bit(Card card) {
        return 1L << (4 * card.rank().ordinal() + card.suit().ordinal());
    }
}
