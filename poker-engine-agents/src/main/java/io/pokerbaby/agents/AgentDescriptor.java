package io.pokerbaby.agents;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Immutable strategy identity fixed before play. The model version and weights
 * digest must be supplied together. Digests are stored in lower-case hex.
 * @param agentId exact, versioned strategy identifier
 * @param observationVersion input schema, ordering and units
 * @param actionVersion action encoding and mapping to engine actions
 * @param modelVersion version of fixed weights, empty for an unweighted strategy
 * @param modelSha256 SHA-256 of those weights, if present
 * @param parametersSha256 SHA-256 of canonical extra parameters, if present
 */
public record AgentDescriptor(String agentId, String observationVersion, String actionVersion,
                              Optional<String> modelVersion, Optional<String> modelSha256,
                              Optional<String> parametersSha256) {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    /** Validates identifiers and the consistency of the optional model identity. */
    public AgentDescriptor {
        requireIdentifier(agentId, "agentId");
        requireIdentifier(observationVersion, "observationVersion");
        requireIdentifier(actionVersion, "actionVersion");
        Objects.requireNonNull(modelVersion, "modelVersion")
                .ifPresent(version -> requireIdentifier(version, "modelVersion"));
        modelSha256 = digest(modelSha256, "modelSha256");
        parametersSha256 = digest(parametersSha256, "parametersSha256");
        if (modelVersion.isPresent() != modelSha256.isPresent()) {
            throw new IllegalArgumentException("modelVersion and modelSha256 must be supplied together");
        }
    }

    /**
     * Describes a strategy using the standard player view and engine actions
     * without weights or additional parameters.
     * @param agentId exact, versioned strategy identifier
     * @return descriptor for the standard synchronous contract
     */
    public static AgentDescriptor standard(String agentId) {
        return new AgentDescriptor(agentId, "player-view-v1", "core-action-v1",
                Optional.empty(), Optional.empty(), Optional.empty());
    }

    private static void requireIdentifier(String value, String field) {
        if (Objects.requireNonNull(value, field).isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException(field + " must be non-blank without surrounding whitespace");
        }
    }

    private static Optional<String> digest(Optional<String> value, String field) {
        return Objects.requireNonNull(value, field).map(hex -> {
            if (!SHA256.matcher(hex).matches()) {
                throw new IllegalArgumentException(field + " must contain 64 hexadecimal digits");
            }
            return hex.toLowerCase(Locale.ROOT);
        });
    }
}
