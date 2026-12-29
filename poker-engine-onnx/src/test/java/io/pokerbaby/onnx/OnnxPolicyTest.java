package io.pokerbaby.onnx;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.ModelAdapter;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OnnxPolicyTest {
    @Test
    void onlyLegalLogitsAffectTheWeights() {
        var mask = List.of(true, false, true, false, false, false, false, false);
        float[] logits = {-10, Float.MAX_VALUE, -10, 0, 0, 0, 0, 0};
        assertEquals(List.of(1d, 0d, 1d, 0d, 0d, 0d, 0d, 0d), OnnxPolicy.weights(logits, mask));
        logits[2] = -11;
        assertEquals(StrictMath.exp(-1), OnnxPolicy.weights(logits, mask).get(2));
        assertThrows(IllegalArgumentException.class, () -> OnnxPolicy.weights(logits, Collections.nCopies(8, false)));
    }

    @Test
    void validateEveryScoreBeforeMasking() {
        var mask = List.of(true, false, true, false, false, false, false, false);
        assertThrows(IllegalArgumentException.class, () -> OnnxPolicy.weights(new float[7], mask));
        assertThrows(IllegalArgumentException.class, () -> OnnxPolicy.weights(new float[8], mask.subList(0, 7)));
        for (float invalid : new float[]{Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY}) {
            for (int index : new int[]{0, 1}) {
                var logits = new float[8];
                logits[index] = invalid;
                assertThrows(IllegalArgumentException.class, () -> OnnxPolicy.weights(logits, mask));
            }
        }
    }

    @Test
    void rejectsWrongSchemaAndDigestBeforeInterpretingModelBytes() {
        byte[] content = {42};
        AgentDescriptor legacy = descriptor(ModelAdapter.OBSERVATION_VERSION, ModelAdapter.ACTION_VERSION);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OnnxPolicy(legacy, content)).getMessage().contains("schemas"));
        AgentDescriptor p1 = descriptor(ModelAdapter.HU_FEATURES_VERSION, ModelAdapter.POT_GRID_VERSION);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OnnxPolicy(p1, content)).getMessage().contains("modelSha256"));
    }

    private static AgentDescriptor descriptor(String observation, String actions) {
        return new AgentDescriptor("G0", observation, actions, Optional.of("G0"),
                Optional.of("0".repeat(64)), Optional.empty());
    }
}
