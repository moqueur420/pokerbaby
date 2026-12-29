import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.agents.ModelOutput;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.SeatChips;
import io.pokerbaby.onnx.OnnxPolicy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.random.RandomGenerator;

/** РД-05/08. Exercises actual decisions with the class-only fixture exported in test_range169.py. */
public class RangeChoices {
    private static HandState deal(String cards) {
        return HandEngine.start(new GameConfig(50, 100), new HandMeta("test", List.of("A", "B")),
                SeatChips.of(10000, 10000), 0,
                Deck.ordered(Arrays.stream(cards.split(" ")).map(Card::parse).toList()));
    }

    private static ModelInput prepare(ModelAdapter adapter, HandState state) {
        return adapter.prepare(state.viewFor(state.actingSeat().orElseThrow()));
    }

    private static void check(HandState state, ModelAdapter adapter, ModelOutput.Policy output,
                              double u, int index, Action action, double probability) {
        var random = new RandomGenerator() {
            int calls;
            @Override public long nextLong() { throw new AssertionError("Expected nextDouble"); }
            @Override public double nextDouble() { calls++; return u; }
        };
        var chosen = adapter.resolve(output.input(), output, random);
        if (random.calls != 1 || chosen.index() != index || !chosen.action().equals(action)
                || chosen.value().orElseThrow() != 0.125
                || Math.abs(chosen.logProb().orElseThrow() - Math.log(probability)) > 1e-5) {
            throw new AssertionError("Unexpected decision " + chosen);
        }
        HandEngine.apply(state, state.actingSeat().orElseThrow(), chosen.action());
    }

    public static void main(String[] args) throws Exception {
        var descriptor = new AgentDescriptor("G0", ModelAdapter.HU_FEATURES_VERSION, ModelAdapter.POT_GRID_VERSION,
                Optional.of("G0"), Optional.of(args[1]), Optional.empty());
        var adapter = new ModelAdapter(descriptor);
        HandState strong = deal("2c As 3d Ks 4s Td Qh 8c 7d");
        HandState weak = deal("2c 7s 3d 2d 4s Td Qh 8c 7d");
        HandState bb = HandEngine.apply(deal("As 2c Ks 3d 4s Td Qh 8c 7d"), 0, Action.raiseTo(300));
        try (var policy = new OnnxPolicy(descriptor, Files.readAllBytes(Path.of(args[0])))) {
            check(strong, adapter, policy.evaluate(prepare(adapter, strong)), 0.5, 3, Action.raiseTo(200), 0.70);
            check(weak, adapter, policy.evaluate(prepare(adapter, weak)), 0.5, 0, Action.fold(), 0.90);
            check(bb, adapter, policy.evaluate(prepare(adapter, bb)), 0.5, 2, Action.call(), 0.80);
        }
        var weights = new ModelOutput.Policy(prepare(adapter, strong), descriptor,
                List.of(0d, 0d, 1d, 3d, 0d, 0d, 0d, 0d), OptionalDouble.of(0.125));
        check(strong, adapter, weights, 0.249, 2, Action.call(), 0.25);
        check(strong, adapter, weights, 0.25, 3, Action.raiseTo(200), 0.75);
    }
}
