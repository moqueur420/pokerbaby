package io.pokerbaby.training;

import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.agents.ModelOutput;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.ActionType;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.SeatChips;
import io.pokerbaby.onnx.OnnxPolicy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.random.RandomGenerator;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Replays the fixed fixtures with all four suit rotations before trusting a frozen policy. */
record PolicyProbes(float[] x, float[] logits, float value, List<Boolean> mask, List<String> actions,
                    double[] probabilities, double u, int index, double logProb) {
    private static final String SUITS = "cdhs";

    private static List<String> fixtures() throws IOException {
        try (var source = PolicyProbes.class.getResourceAsStream("/positions.tsv")) {
            if (source == null) throw new IOException("Missing reference positions");
            return new String(source.readAllBytes(), UTF_8).lines().skip(1).toList();
        }
    }

    static void verify(OnnxPolicy policy, ModelAdapter adapter, PolicyProbes[] probes) throws IOException {
        var rows = fixtures();
        if (probes.length < 32 || probes.length != rows.size() * 4) {
            throw new IllegalArgumentException("Expected 32 PyTorch probes");
        }
        for (int rotation = 0; rotation < 4; rotation++) {
            var group = new ArrayList<ModelInput>();
            String order = SUITS.substring(rotation) + SUITS.substring(0, rotation);
            for (var row : rows) group.add(replay(row.split("\t"), order, adapter));
            for (int i = 0; i < group.size(); i++) {
                var ref = probes[rotation * group.size() + i];
                var input = group.get(i);
                ref.checkInput(input, ref.x);
                policy.verify(input.x(), ref.logits, ref.value);
                ref.check(adapter, input, policy.evaluate(input));
            }
            var replies = policy.evaluateBatch(group);
            for (int i = 0; i < group.size(); i++) {
                probes[rotation * group.size() + i].check(adapter, group.get(i), replies.get(i));
            }
        }
    }

    private void checkInput(ModelInput input, float[] expected) {
        if (!Arrays.equals(input.x(), expected) || !input.mask().equals(mask)
                || actions.size() != 8 || probabilities.length != 8 || !(u >= 0 && u < 1)) {
            throw new IllegalArgumentException("PyTorch probe input or mask mismatch");
        }
        for (int j = 0; j < 8; j++) {
            var token = actions.get(j);
            if (input.mask().get(j) ? !input.action(j).equals(action(token)) : !token.equals("-")) {
                throw new IllegalArgumentException("PyTorch probe action mismatch at " + j);
            }
        }
    }

    /** For a symmetric profile, all common renamings must match the first eight original references. */
    static int verifySuits(OnnxPolicy policy, ModelAdapter adapter, PolicyProbes[] probes) throws IOException {
        var rows = fixtures();
        var orders = new ArrayList<String>();
        permutations("", SUITS, orders);
        for (String order : orders) {
            var batch = new ArrayList<ModelInput>();
            for (int i = 0; i < rows.size(); i++) {
                var ref = probes[i];
                var input = replay(rows.get(i).split("\t"), order, adapter);
                var expected = ref.x.clone();
                for (int j = 0; j < 104; j++) {
                    expected[4 * (j / 4) + SUITS.indexOf(order.charAt(j % 4))] = ref.x[j];
                }
                ref.checkInput(input, expected);
                policy.verify(input.x(), ref.logits, ref.value);
                ref.check(adapter, input, policy.evaluate(input));
                batch.add(input);
            }
            var refs = Arrays.asList(probes).subList(0, rows.size());
            checkBatch(policy, adapter, batch, refs);
            checkBatch(policy, adapter, batch.reversed(), refs.reversed());
        }
        return orders.size() * rows.size();
    }

    private static void permutations(String prefix, String suits, List<String> orders) {
        if (suits.isEmpty()) orders.add(prefix);
        for (int i = 0; i < suits.length(); i++) {
            permutations(prefix + suits.charAt(i), suits.substring(0, i) + suits.substring(i + 1), orders);
        }
    }

    private static void checkBatch(OnnxPolicy policy, ModelAdapter adapter, List<ModelInput> batch,
                                   List<PolicyProbes> refs) {
        var values = new float[refs.size()];
        for (int i = 0; i < values.length; i++) values[i] = refs.get(i).value;
        var scores = refs.stream().map(PolicyProbes::logits).toArray(float[][]::new);
        var actual = policy.verifyBatch(batch, scores, values);
        for (int i = 0; i < batch.size(); i++) refs.get(i).check(adapter, batch.get(i), actual.get(i));
    }

    private static ModelInput replay(String[] fields, String order, ModelAdapter adapter) {
        var deck = Deck.ordered(Arrays.stream(fields[6].split(" ")).map(card -> {
            int suit = SUITS.indexOf(card.charAt(1));
            return Card.parse(card.substring(0, 1) + order.charAt(suit));
        }).toList());
        var state = HandEngine.start(new GameConfig(Long.parseLong(fields[4]), Long.parseLong(fields[5])),
                new HandMeta("probe", List.of("A", "B")), SeatChips.of(Long.parseLong(fields[2]),
                        Long.parseLong(fields[3])), Integer.parseInt(fields[1]), deck);
        if (!fields[7].equals("-")) {
            for (String token : fields[7].split(",")) {
                state = HandEngine.apply(state, state.actingSeat().orElseThrow(), action(token));
            }
        }
        return adapter.prepare(state.viewFor(state.actingSeat().orElseThrow()));
    }

    private static Action action(String token) {
        String[] parts = token.split(":");
        return new Action(ActionType.valueOf(parts[0]),
                parts.length == 2 ? OptionalLong.of(Long.parseLong(parts[1])) : OptionalLong.empty());
    }

    private void check(ModelAdapter adapter, ModelInput input, ModelOutput.Policy output) {
        var random = new RandomGenerator() {
            int calls;
            @Override public long nextLong() { throw new IllegalStateException("Expected one double"); }
            @Override public double nextDouble() { calls++; return u; }
        };
        var chosen = adapter.resolve(input, output, random);
        if (random.calls != 1 || chosen.index() != index || !chosen.action().equals(action(actions.get(index)))) {
            throw new IllegalArgumentException("PyTorch probe decision mismatch");
        }
        double sum = 0;
        for (double weight : output.weights()) sum += weight;
        double normalized = 0;
        for (int j = 0; j < probabilities.length; j++) {
            double actual = output.weights().get(j) / sum;
            normalized += actual;
            if (!mask.get(j) && (actual != 0 || probabilities[j] != 0)) {
                throw new IllegalArgumentException("Nonzero masked probe probability");
            }
            compare(actual, probabilities[j]);
        }
        if (Math.abs(normalized - 1) > 1e-6 || Math.abs(Arrays.stream(probabilities).sum() - 1) > 1e-6) {
            throw new IllegalArgumentException("Unnormalized probe probabilities");
        }
        compare(chosen.logProb().orElseThrow(), logProb);
        compare(chosen.value().orElseThrow(), value);
    }

    private static void compare(double actual, double expected) {
        if (!Double.isFinite(actual) || !Double.isFinite(expected)
                || Math.abs(actual - expected) > 1e-5 + 1e-5 * Math.abs(expected)) {
            throw new IllegalArgumentException("ONNX policy differs from PyTorch reference");
        }
    }
}
