package io.pokerbaby.training;

import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.SeatChips;
import io.pokerbaby.onnx.OnnxPolicy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** Synthetic preflop positions. No PB1 deals, sampling or training records. */
final class RangeProbes {
    private static final List<Card> CARDS = Deck.standard().cards().stream()
            .sorted(Comparator.comparing(Card::rank).thenComparing(Card::suit)).toList();
    private static final GameConfig TABLE = new GameConfig(50, 100);
    private static final HandMeta PLAYERS = new HandMeta("range169", List.of("0", "1"));

    private RangeProbes() {}

    record Spot(String name, float[] context, List<Boolean> mask, List<String> actions,
                List<double[]> probabilities) {}

    static List<Spot> measure(OnnxPolicy policy, ModelAdapter adapter) {
        return List.of(spot("BTN_FIRST", null, policy, adapter),
                spot("BB_VS_LIMP", Action.call(), policy, adapter),
                spot("BB_VS_2BB", Action.raiseTo(200), policy, adapter),
                spot("BB_VS_3BB", Action.raiseTo(300), policy, adapter));
    }

    private static Spot spot(String name, Action opening, OnnxPolicy policy, ModelAdapter adapter) {
        // Rank-major enumeration matches the two x planes. Only the acting
        // player's two cards vary within any one row group.
        var probabilities = new ArrayList<double[]>(1326);
        Spot result = null;
        for (int a = 0; a < CARDS.size(); a++) {
            for (int b = a + 1; b < CARDS.size(); b++) {
                ModelInput input = position(a, b, opening, adapter);
                float[] x = input.x();
                var context = Arrays.copyOfRange(x, 104, x.length);
                if (x[a] != 1 || x[b] != 1) throw new IllegalStateException("Wrong cards in " + name);
                List<String> actions = input.actions().stream().map(move -> move.map(action ->
                        action.type().name() + (action.to().isPresent() ? ":" + action.to().getAsLong() : ""))
                        .orElse("-")).toList();
                if (result == null) {
                    result = new Spot(name, context, input.mask(), actions, probabilities);
                } else if (!Arrays.equals(context, result.context) || !result.mask.equals(input.mask())
                        || !result.actions.equals(actions)) {
                    throw new IllegalStateException("Preflop context changed in " + name);
                }
                var output = policy.evaluate(input);
                adapter.validate(input, output);
                double sum = 0;
                for (double weight : output.weights()) sum += weight;
                double[] row = new double[8];
                for (int i = 0; i < row.length; i++) row[i] = output.weights().get(i) / sum;
                probabilities.add(row);
            }
        }
        return result;
    }

    private static ModelInput position(int a, int b, Action opening, ModelAdapter adapter) {
        var rest = new ArrayList<Card>(7);
        for (int i = 0; rest.size() < 7; i++) {
            if (i != a && i != b) rest.add(CARDS.get(i));
        }
        // The BB is dealt the first card, the button the second.
        int offset = opening == null ? 1 : 0;
        rest.add(offset, CARDS.get(a));
        rest.add(offset + 2, CARDS.get(b));
        var state = HandEngine.start(TABLE, PLAYERS, SeatChips.of(10000, 10000), 0, Deck.ordered(rest));
        if (opening != null) state = HandEngine.apply(state, 0, opening);
        return adapter.prepare(state.viewFor(state.actingSeat().orElseThrow()));
    }
}
