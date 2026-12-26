package io.pokerbaby.agents;

import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.SeatChips;

/** hu-features-v1. Only a detached, pre-action observation crosses this boundary. */
final class HeadsUpFeatures {
    private HeadsUpFeatures() {}

    static float[] encode(ModelInput.Features view) {
        float[] x = new float[ModelInput.HU_FEATURE_COUNT];
        for (Card card : view.holeCards()) x[index(card)] = 1;
        for (Card card : view.board()) x[52 + index(card)] = 1;
        int street = switch (view.street()) {
            case PREFLOP -> 104;
            case FLOP -> 105;
            case TURN -> 106;
            case RIVER -> 107;
            default -> throw new IllegalArgumentException("No model decision on " + view.street());
        };
        x[street] = 1;
        int seat = view.seat();
        long bb = view.config().bigBlind();
        x[108] = seat == view.buttonSeat() ? 1 : 0;
        x[109] = (float) ((double) view.config().smallBlind() / bb);
        pair(x, 110, view.startingStacks(), seat, bb);
        pair(x, 112, view.stacks(), seat, bb);
        pair(x, 114, view.streetBets(), seat, bb);
        pair(x, 116, view.contributions(), seat, bb);
        var legal = view.legalActions();
        x[118] = chips(view.pot(), bb);
        x[119] = chips(view.lastRaiseIncrement(), bb);
        x[120] = chips(legal.callAmount(), bb);
        legal.bet().or(legal::raise).ifPresent(range -> {
            x[121] = chips(range.minTo(), bb);
            x[122] = chips(range.maxTo(), bb);
        });
        x[123] = legal.canBet() ? 1 : 0;
        x[124] = legal.canRaise() ? 1 : 0;
        for (var event : view.history().reversed()) {
            if (event instanceof HandEvent.DealBoard) break;
            if (event instanceof HandEvent.ActionTaken move && move.seat() != seat) {
                switch (move.action().type()) {
                    case CHECK -> x[125]++;
                    case CALL -> x[126]++;
                    case BET, RAISE -> x[127]++;
                    case FOLD -> throw new IllegalArgumentException("Decision after fold");
                }
            }
        }
        for (int i = 125; i < 128; i++) x[i] = Math.min(x[i], 8) / 8;
        return x;
    }

    private static int index(Card card) {
        return 4 * card.rank().ordinal() + card.suit().ordinal();
    }

    private static void pair(float[] x, int offset, SeatChips stacks, int seat, long bb) {
        x[offset] = chips(stacks.get(seat), bb);
        x[offset + 1] = chips(stacks.get(1 - seat), bb);
    }

    private static float chips(long amount, long bb) {
        return (float) ((double) amount / (amount + bb));
    }
}
