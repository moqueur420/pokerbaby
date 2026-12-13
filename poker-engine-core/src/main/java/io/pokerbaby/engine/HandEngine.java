package io.pokerbaby.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

import io.pokerbaby.engine.IllegalActionException.Code;

/** Pure heads-up no-limit hold'em operations; randomness and metadata are caller-owned. */
public final class HandEngine {
    private HandEngine() {
    }

    /**
     * Posts blinds, deals alternating hole cards starting off the button, then
     * returns the first decision or automatically settles an unavoidable all-in.
     * @param config configured blinds
     * @param meta externally supplied identifiers and optional timestamp
     * @param stacks positive hand-start stacks, total at most 2 * 10^12
     * @param buttonSeat small-blind seat, 0 or 1
     * @param deck immutable deck with at least nine undrawn cards
     * @return a new immutable hand state; no input is modified
     * @throws IllegalArgumentException if stacks, seat or remaining deck are invalid
     */
    public static HandState start(GameConfig config, HandMeta meta, SeatChips stacks,
                                  int buttonSeat, Deck deck) {
        HandHistory history = HandHistory.empty(config, meta, stacks, buttonSeat);
        Objects.requireNonNull(deck, "deck").requireRemaining(9);
        Transition next = new Transition(history, deck);
        next.postBlind(buttonSeat);
        next.postBlind(1 - buttonSeat);
        for (int round = 0; round < 2; round++) {
            next.holeCards.get(1 - buttonSeat).add(next.draw());
            next.holeCards.get(buttonSeat).add(next.draw());
        }
        for (int seat = 0; seat < 2; seat++) {
            next.events = next.events.append(new HandEvent.DealHole(seat, next.holeCards.get(seat)));
        }
        next.advance();
        return next.state();
    }

    /**
     * Computes actions for the next actor, including capped calls and short all-ins.
     * @param state full non-null engine state
     * @return immutable available actions; empty for a completed hand
     */
    public static LegalActions legalActions(HandState state) {
        Objects.requireNonNull(state, "state");
        if (state.isComplete()) {
            return LegalActions.none();
        }
        int seat = state.actingSeat().orElseThrow();
        return BettingRules.legal(state.config(), state.stacks(), state.streetBets(), state.lastRaiseIncrement(), seat);
    }

    /**
     * Restores a validated decision snapshot using an explicitly supplied remaining deck.
     * Both players' hole cards must be known. The history prefix is replayed to reject
     * forged betting context and intermediate automatic-transition snapshots.
     * @param snapshot a non-null decision snapshot with its history prefix
     * @param remainingDeck undrawn cards, disjoint from all dealt cards
     * @return a full state ready for {@link #apply}
     * @throws IllegalArgumentException if the snapshot or deck cannot be resumed
     */
    public static HandState resume(HandSnapshot snapshot, Deck remainingDeck) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(remainingDeck, "remainingDeck");
        verifySnapshot(snapshot);
        return restored(snapshot, remainingDeck);
    }

    private static void verifySnapshot(HandSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        if (!snapshot.decisionPoint() || snapshot.isComplete()
                || snapshot.holeCards().stream().anyMatch(cards -> cards.size() != 2)) {
            throw new IllegalArgumentException("Resume requires a decision and both known hands");
        }
        HandSnapshot verified = HandReplayer.replay(snapshot.history()).lastSnapshot();
        if (!verified.equals(snapshot)) {
            throw new IllegalArgumentException("Snapshot disagrees with its history prefix");
        }
    }

    /**
     * Restores a decision after verifying the exact deal against the original deck.
     * @param snapshot decision with both private hands known
     * @param originalDeck deck at its original start position, possibly nonzero
     * @return the restored full state with the correct cursor
     * @throws IllegalArgumentException if the snapshot or deck is inconsistent
     * @throws NullPointerException if either argument is null
     */
    public static HandState resumeFromDeck(HandSnapshot snapshot, Deck originalDeck) {
        Objects.requireNonNull(originalDeck, "originalDeck");
        verifySnapshot(snapshot);
        int button = snapshot.history().header().buttonSeat();
        Deck remaining = originalDeck;
        for (int round = 0; round < 2; round++) {
            remaining = verifyDraw(remaining, snapshot.holeCards().get(1 - button).get(round));
            remaining = verifyDraw(remaining, snapshot.holeCards().get(button).get(round));
        }
        for (Card card : snapshot.board()) remaining = verifyDraw(remaining, card);
        return restored(snapshot, remaining);
    }

    private static Deck verifyDraw(Deck deck, Card expected) {
        deck.requireRemaining(1);
        var draw = deck.draw();
        if (!draw.card().equals(expected)) throw new IllegalArgumentException("Original deck disagrees with deal");
        return draw.deck();
    }

    private static HandState restored(HandSnapshot snapshot, Deck remainingDeck) {
        remainingDeck.requireRemaining(5 - snapshot.board().size());
        return new HandState(snapshot.street(), snapshot.board(), snapshot.holeCards(), snapshot.stacks(),
                snapshot.streetBets(), snapshot.contributions(), snapshot.actingSeat(), snapshot.lastRaiseIncrement(),
                snapshot.actedSeats(), remainingDeck, snapshot.history(), Optional.empty());
    }

    /**
     * Applies one legal action, then performs all automatic dealing and payouts.
     * Rejected actions leave the original state and history intact.
     * @param state immutable full engine state
     * @param seat acting seat, 0 or 1
     * @param action structurally valid requested action
     * @return a new decision or completed state
     * @throws IllegalArgumentException if seat is not 0 or 1
     * @throws IllegalActionException if the turn, action type or amount is illegal
     */
    public static HandState apply(HandState state, int seat, Action action) {
        Objects.requireNonNull(state, "state");
        Checks.seat(seat);
        Objects.requireNonNull(action, "action");
        if (state.isComplete()) {
            throw rejected(Code.HAND_COMPLETE, "The hand is complete");
        }
        if (state.actingSeat().orElseThrow() != seat) {
            throw rejected(Code.NOT_YOUR_TURN, "The other player must act");
        }
        Transition next = new Transition(state);
        next.act(action);
        next.events = next.events.append(new HandEvent.ActionTaken(seat, action));
        if (action.type() == ActionType.FOLD) {
            next.finish(OptionalInt.of(next.actor), List.of());
        } else {
            next.advance();
        }
        return next.state();
    }

    private static IllegalActionException rejected(Code code, String message) {
        return new IllegalActionException(code, message);
    }

    // Mutable work is local to one invocation and never escapes. Only state() publishes it.
    private static final class Transition extends HandMachine {
        private final List<List<Card>> holeCards;
        private Deck deck;
        private SeatChips returnedChips = SeatChips.of(0, 0);
        private Optional<HandResult> result = Optional.empty();

        private Transition(HandHistory history, Deck deck) {
            super(history.header());
            this.holeCards = List.of(new ArrayList<>(2), new ArrayList<>(2));
            this.deck = deck;
        }

        private Transition(HandState state) {
            super(state);
            this.holeCards = state.holeCards();
            this.deck = state.deck();
        }

        private void postBlind(int seat) {
            events = events.append(new HandEvent.PostBlind(seat, blind(seat)));
        }

        private Card draw() {
            Deck.Draw draw = deck.draw();
            deck = draw.deck();
            return draw.card();
        }

        private void advance() {
            switch (next()) {
                case DECISION -> { }
                case BOARD -> dealNextStreet();
                case SHOWDOWN -> showdown();
                case RUNOUT -> {
                    returnUncalled();
                    while (board.size() < 5) dealNextStreet();
                    showdown();
                }
            }
        }

        private void dealNextStreet() {
            Street next = BettingRules.nextStreet(street);
            int count = next == Street.FLOP ? 3 : 1;
            List<Card> dealt = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                dealt.add(draw());
            }
            openStreet(next, dealt);
            events = events.append(new HandEvent.DealBoard(street, dealt));
        }

        private void returnUncalled() {
            var refund = refundExcess();
            if (refund != null) {
                returnedChips = returnedChips.with(refund.seat(), refund.amount());
                events = events.append(refund);
            }
        }

        private void showdown() {
            List<HandRank> ranks = new ArrayList<>(2);
            for (int seat = 0; seat < 2; seat++) {
                HandRank rank = evaluate(holeCards.get(seat));
                ranks.add(rank);
                events = events.append(new HandEvent.Showdown(seat, holeCards.get(seat), rank.category()));
            }
            finish(winner(ranks.get(0), ranks.get(1)), ranks);
        }

        private void finish(OptionalInt winner, List<HandRank> ranks) {
            returnUncalled();
            SeatChips settled = contributions;
            SeatChips payouts = HandResult.splitPot(contributions.total(), winner, header.buttonSeat());
            for (int seat = 0; seat < 2; seat++) {
                long payout = payouts.get(seat);
                if (payout > 0) {
                    pay(seat, payout);
                    events = events.append(new HandEvent.Payout(seat, payout));
                }
            }
            result = Optional.of(new HandResult(header, winner, settled, returnedChips, payouts, stacks, ranks));
        }

        private HandState state() {
            return new HandState(street, board, holeCards, stacks, bets, contributions,
                    actor < 0 ? OptionalInt.empty() : OptionalInt.of(actor), increment,
                    BettingRules.seats(acted), deck, new HandHistory(header, events), result);
        }
    }
}
