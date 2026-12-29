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

    private record Predictions(float[][] logits, float[][] values) {}

    private Predictions predict(float[] x, int rows) {
        if (x.length != rows * ModelInput.HU_FEATURE_COUNT) throw new IllegalArgumentException("Invalid x width");
        try (var tensor = OnnxTensor.createTensor(ENV, FloatBuffer.wrap(x), new long[]{rows, ModelInput.HU_FEATURE_COUNT});
             var result = session.run(Map.of("x", tensor))) {
            var logits = (float[][]) result.get("logits").orElseThrow().getValue();
            var values = (float[][]) result.get("value").orElseThrow().getValue();
            // Metadata only declares the batch dimension dynamic. Check the actual result too.
            if (logits.length != rows || logits[0].length != 8 || values.length != rows || values[0].length != 1) {
                throw new IllegalStateException("Expected logits[" + rows + ",8] and value[" + rows + ",1]");
            }
            for (float[] row : values) {
                if (!Float.isFinite(row[0])) throw new IllegalStateException("Non-finite value");
            }
            return new Predictions(logits, values);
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
        if (logits.length != 8) throw new IllegalArgumentException("Invalid reference logits");
        for (float feature : x) {
            if (!Float.isFinite(feature)) throw new IllegalArgumentException("Non-finite reference input");
        }
        var prediction = predict(x, 1);
        for (int i = 0; i < logits.length; i++) compare(prediction.logits[0][i], logits[i]);
        compare(prediction.values[0][0], value);
    }

    /**
     * Exercise the physical dynamic batch dimension for offline parity checks only.
     * Actual table decisions always use the single-row path.
     * @param inputs independently prepared positions
     * @param logits unmasked reference scores in the same order
     * @param values reference returns
     * @return the batch predictions for checking masks and action selection
     */
    public List<ModelOutput.Policy> verifyBatch(List<ModelInput> inputs, float[][] logits, float[] values) {
        int rows = inputs.size();
        if (rows == 0 || rows != logits.length || rows != values.length) {
            throw new IllegalArgumentException("Invalid reference batch");
        }
        float[] x = new float[Math.multiplyExact(rows, ModelInput.HU_FEATURE_COUNT)];
        for (int i = 0; i < rows; i++) {
            if (!descriptor.equals(inputs.get(i).descriptor()) || logits[i].length != 8) {
                throw new IllegalArgumentException("Incompatible reference row");
            }
            System.arraycopy(inputs.get(i).x(), 0, x, i * ModelInput.HU_FEATURE_COUNT, ModelInput.HU_FEATURE_COUNT);
        }
        var predictions = predict(x, rows);
        var outputs = new ArrayList<ModelOutput.Policy>(rows);
        for (int i = 0; i < rows; i++) {
            for (int j = 0; j < 8; j++) compare(predictions.logits[i][j], logits[i][j]);
            compare(predictions.values[i][0], values[i]);
            outputs.add(output(inputs.get(i), predictions, i));
        }
        return List.copyOf(outputs);
    }

    private static void compare(float actual, float reference) {
        if (!Float.isFinite(actual) || !Float.isFinite(reference)
                || Math.abs((double) actual - reference) > 1e-5 + 1e-5 * Math.abs(reference)) {
            throw new IllegalArgumentException("ONNX prediction differs from PyTorch reference");
        }
    }

    @Override public ModelOutput.Policy evaluate(ModelInput input) {
        if (!descriptor.equals(input.descriptor())) throw new IllegalArgumentException("Unexpected model version");
        return output(input, predict(input.x(), 1), 0);
    }

    private ModelOutput.Policy output(ModelInput input, Predictions predictions, int row) {
        return new ModelOutput.Policy(input, descriptor, weights(predictions.logits[row], input.mask()),
                OptionalDouble.of(predictions.values[row][0]));
    }

    /**
     * Evaluates one homogeneous group in request order using the reference N=1 path.
     * @param inputs positions belonging to this frozen policy
     * @return one prediction per input, retaining the original input objects
     */
    public List<ModelOutput.Policy> evaluateBatch(List<ModelInput> inputs) {
        return inputs.stream().map(this::evaluate).toList();
    }

    static List<Double> weights(float[] logits, List<Boolean> mask) {
        if (logits.length != 8 || mask.size() != 8) throw new IllegalArgumentException("Expected eight actions");
        double max = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < logits.length; i++) {
            if (!Float.isFinite(logits[i])) throw new IllegalArgumentException("Non-finite logit at index " + i);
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
