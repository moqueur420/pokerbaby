package io.pokerbaby.onnx;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.agents.ModelOutput;
import io.pokerbaby.agents.SinglePositionEvaluator;

import java.nio.FloatBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

/** Frozen CPU policy. Each evaluation is one row, even when requested by a batch worker. */
public final class OnnxPolicy implements SinglePositionEvaluator, AutoCloseable {
    private static final OrtEnvironment ENV = OrtEnvironment.getEnvironment();
    private final AgentDescriptor descriptor;
    private final OrtSession session;

    /**
     * Initializes the native CPU runtime for the environment check.
     * @return ONNX Runtime version
     */
    public static String runtimeVersion() {
        return ENV.getVersion();
    }

    /**
     * Verifies and loads the same bytes. No external weights are required.
     * @param descriptor fixed P1 model identity including its SHA-256
     * @param graph complete ONNX graph
     */
    public OnnxPolicy(AgentDescriptor descriptor, byte[] graph) {
        this.descriptor = descriptor;
        if (!descriptor.observationVersion().equals(ModelAdapter.HU_FEATURES_VERSION)
                || !descriptor.actionVersion().equals(ModelAdapter.POT_GRID_VERSION)) {
            throw new IllegalArgumentException("Expected P1 input and action schemas");
        }
        byte[] snapshot = graph.clone();
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(snapshot));
            if (descriptor.modelSha256().filter(digest::equals).isEmpty()) {
                throw new IllegalArgumentException("modelSha256 mismatch for " + descriptor.agentId());
            }
            try (var options = new OrtSession.SessionOptions()) {
                options.setIntraOpNumThreads(1);
                options.setInterOpNumThreads(1);
                session = ENV.createSession(snapshot, options);
            }
            try {
                check(session.getInputInfo(), Map.of("x", ModelInput.HU_FEATURE_COUNT));
                check(session.getOutputInfo(), Map.of("logits", 8, "value", 1));
            } catch (RuntimeException | OrtException failure) {
                close();
                throw failure;
            }
        } catch (OrtException | NoSuchAlgorithmException ex) {
            throw new IllegalArgumentException("Cannot initialize ONNX model " + descriptor.agentId(), ex);
        }
    }

    private static void check(Map<String, NodeInfo> tensors, Map<String, Integer> expected) {
        if (!tensors.keySet().equals(expected.keySet())) {
            throw new IllegalArgumentException("Unexpected ONNX tensor names " + tensors.keySet());
        }
        expected.forEach((name, width) -> {
            if (!(tensors.get(name).getInfo() instanceof TensorInfo tensor)
                    || tensor.type != OnnxJavaType.FLOAT || tensor.getShape().length != 2
                    || tensor.getShape()[0] != -1 || tensor.getShape()[1] != width) {
                throw new IllegalArgumentException("Expected float32[N," + width + "] for " + name);
            }
        });
    }

    private record Prediction(float[] logits, float value) {}

    private Prediction predict(float[] x) {
        if (x.length != ModelInput.HU_FEATURE_COUNT) throw new IllegalArgumentException("Invalid x width");
        try (var tensor = OnnxTensor.createTensor(ENV, FloatBuffer.wrap(x), new long[]{1, x.length});
             var result = session.run(Map.of("x", tensor))) {
            var logits = ((float[][]) result.get("logits").orElseThrow().getValue())[0];
            float value = ((float[][]) result.get("value").orElseThrow().getValue())[0][0];
            for (float logit : logits) {
                if (!Float.isFinite(logit)) throw new IllegalStateException("Non-finite logit");
            }
            if (!Float.isFinite(value)) throw new IllegalStateException("Non-finite value");
            return new Prediction(logits, value);
        } catch (OrtException ex) {
            throw new IllegalStateException("ONNX inference failed", ex);
        }
    }

    /**
     * Checks one exported PyTorch reference row before playing.
     * @param x actor's position
     * @param logits unmasked reference logits
     * @param value expected return in big blinds
     */
    public void verify(float[] x, float[] logits, float value) {
        var prediction = predict(x);
        if (logits.length != 8) throw new IllegalArgumentException("Invalid reference logits");
        for (int i = 0; i < logits.length; i++) compare(prediction.logits[i], logits[i]);
        compare(prediction.value, value);
    }

    private static void compare(float actual, float reference) {
        if (!Float.isFinite(reference) || Math.abs((double) actual - reference) > 1e-5 + 1e-5 * Math.abs(reference)) {
            throw new IllegalArgumentException("ONNX prediction differs from PyTorch reference");
        }
    }

    @Override public ModelOutput.Policy evaluate(ModelInput input) {
        if (!descriptor.equals(input.descriptor())) throw new IllegalArgumentException("Unexpected model version");
        var prediction = predict(input.x());
        return new ModelOutput.Policy(input, descriptor, weights(prediction.logits, input.mask()),
                OptionalDouble.of(prediction.value));
    }

    static List<Double> weights(float[] logits, List<Boolean> mask) {
        double max = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < logits.length; i++) {
            if (mask.get(i)) max = Math.max(max, logits[i]);
        }
        if (!Double.isFinite(max)) throw new IllegalArgumentException("Empty or invalid action mask");
        var result = new ArrayList<Double>(logits.length);
        for (int i = 0; i < logits.length; i++) {
            result.add(mask.get(i) ? StrictMath.exp(logits[i] - max) : 0.0);
        }
        return result;
    }

    @Override public void close() {
        try {
            session.close();
        } catch (OrtException ex) {
            throw new IllegalStateException("Cannot close ONNX session", ex);
        }
    }
}
