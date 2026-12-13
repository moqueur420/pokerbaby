package io.pokerbaby.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

/** Mutable working state of one transition or one replay. Never published to callers. */
abstract class HandMachine {
    enum Next { DECISION, BOARD, RUNOUT, SHOWDOWN }

    final HandHistory.Header header;
    EventLog events = EventLog.EMPTY;
    final List<Card> board;
    Street street = Street.PREFLOP;
    SeatChips stacks;
    SeatChips bets = SeatChips.of(0, 0);
    SeatChips contributions = SeatChips.of(0, 0);
    long increment;
    int actor;
    int acted;

    HandMachine(HandHistory.Header header) {
        this.header = header;
        board = new ArrayList<>(5);
        stacks = header.startingStacks();
        increment = header.config().bigBlind();
        actor = header.buttonSeat();
    }

    HandMachine(HandState state) {
        header = state.history().header();
        events = state.history().log();
        board = new ArrayList<>(state.board());
        street = state.street();
        stacks = state.stacks();
        bets = state.streetBets();
        contributions = state.contributions();
        increment = state.lastRaiseIncrement();
        actor = state.actingSeat().orElseThrow();
        acted = BettingRules.actedMask(state.actedSeats());
    }

    final long blind(int seat) {
        long requested = seat == header.buttonSeat() ? header.config().smallBlind() : header.config().bigBlind();
        long amount = Math.min(requested, stacks.get(seat));
        commit(seat, amount);
        return amount;
    }

    private void commit(int seat, long amount) {
        stacks = stacks.with(seat, Math.subtractExact(stacks.get(seat), amount));
        bets = bets.with(seat, Math.addExact(bets.get(seat), amount));
        contributions = contributions.with(seat, Math.addExact(contributions.get(seat), amount));
    }

    final void act(Action action) {
        LegalActions legal = BettingRules.legal(header.config(), stacks, bets, increment, actor);
        BettingRules.validate(action, legal);
        acted |= 1 << actor;
        switch (action.type()) {
            case FOLD, CHECK -> { }
            case CALL -> commit(actor, legal.callAmount());
            case BET, RAISE -> {
                long to = action.to().orElseThrow();
                increment = Math.max(increment, Math.subtractExact(to, bets.get(1 - actor)));
                commit(actor, Math.subtractExact(to, bets.get(actor)));
            }
        }
        actor = 1 - actor;
    }

    final Next next() {
        if (BettingRules.runout(stacks, bets)) return Next.RUNOUT;
        if (stacks.get(0) == 0 || stacks.get(1) == 0) {
            actor = stacks.get(0) == 0 ? 1 : 0;
        } else if (BettingRules.roundClosed(bets, acted)) {
            return street == Street.RIVER ? Next.SHOWDOWN : Next.BOARD;
        }
        return Next.DECISION;
    }

    final void openStreet(Street next, List<Card> cards) {
        street = next;
        board.addAll(cards);
        bets = SeatChips.of(0, 0);
        increment = header.config().bigBlind();
        acted = 0;
        actor = 1 - header.buttonSeat();
    }

    final HandEvent.ReturnUncalled refundExcess() {
        int seat = contributions.get(0) > contributions.get(1) ? 0 : 1;
        long amount = Math.subtractExact(contributions.get(seat), contributions.get(1 - seat));
        if (amount == 0) return null;
        stacks = stacks.with(seat, Math.addExact(stacks.get(seat), amount));
        bets = bets.with(seat, Math.subtractExact(bets.get(seat), amount));
        contributions = contributions.with(seat, Math.subtractExact(contributions.get(seat), amount));
        return new HandEvent.ReturnUncalled(seat, amount);
    }

    final HandRank evaluate(List<Card> cards) {
        List<Card> available = new ArrayList<>(7);
        available.addAll(cards);
        available.addAll(board);
        return HandEvaluator.evaluate(available);
    }

    static OptionalInt winner(HandRank first, HandRank second) {
        int comparison = first.compareTo(second);
        return comparison == 0 ? OptionalInt.empty() : OptionalInt.of(comparison > 0 ? 0 : 1);
    }

    final void pay(int recipient, long amount) {
        stacks = stacks.with(recipient, Math.addExact(stacks.get(recipient), amount));
        // A split pot is still visible between the two recorded payments.
        for (int seat = 0; seat < 2; seat++) {
            long taken = Math.min(amount, contributions.get(seat));
            contributions = contributions.with(seat, Math.subtractExact(contributions.get(seat), taken));
            bets = bets.with(seat, Math.min(bets.get(seat), contributions.get(seat)));
            amount -= taken;
        }
        if (contributions.total() == 0) {
            street = Street.COMPLETE;
            actor = -1;
            acted = 0;
        }
    }
}
