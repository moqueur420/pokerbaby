package io.pokerbaby.agents;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** P0.3 §8.3. Strategy, input, actions, weights and extra parameters have distinct identities. */
class AgentDescriptorTest {
    private static final Optional<String> NONE = Optional.empty();
    private static final Optional<String> VERSION = Optional.of("weights-v2");
    private static final Optional<String> WEIGHTS = Optional.of("ab".repeat(32));
    private static final Optional<String> PARAMETERS = Optional.of("12".repeat(32));

    @Test
    void standardStrategyUsesTheCoreContractWithoutModelMetadata() {
        assertEquals(new AgentDescriptor("sample-v1", "player-view-v1", "core-action-v1", NONE, NONE, NONE),
                AgentDescriptor.standard("sample-v1"));
    }

    @Test
    void preservesIndependentVersionsAndCanonicalDigests() {
        var descriptor = new AgentDescriptor("custom-v1", "features-v2", "sizes-v3",
                VERSION, Optional.of("AB".repeat(32)), PARAMETERS);
        assertEquals("custom-v1", descriptor.agentId());
        assertEquals("features-v2", descriptor.observationVersion());
        assertEquals("sizes-v3", descriptor.actionVersion());
        assertEquals(VERSION, descriptor.modelVersion());
        assertEquals(WEIGHTS, descriptor.modelSha256());
        assertEquals(PARAMETERS, descriptor.parametersSha256());
        assertNotEquals(descriptor, new AgentDescriptor("custom-v1", "features-v2", "sizes-v3",
                VERSION, WEIGHTS, NONE));
    }

    @Test
    void extraParametersCanIdentifyAnUnweightedStrategy() {
        var descriptor = new AgentDescriptor("test-v1", "player-view-v1", "core-action-v1", NONE, NONE, PARAMETERS);
        assertEquals(PARAMETERS, descriptor.parametersSha256());
        assertNotEquals(AgentDescriptor.standard("test-v1"), descriptor);
    }

    @Test
    void rejectsMissingOrAmbiguousIdentifiers() {
        assertThrows(NullPointerException.class, () -> AgentDescriptor.standard(null));
        assertThrows(IllegalArgumentException.class, () -> AgentDescriptor.standard(" "));
        assertThrows(IllegalArgumentException.class, () -> AgentDescriptor.standard(" test-v1"));
        assertThrows(IllegalArgumentException.class, () ->
                new AgentDescriptor("test-v1", "", "actions-v1", NONE, NONE, NONE));
        assertThrows(IllegalArgumentException.class, () ->
                new AgentDescriptor("test-v1", "input-v1", " ", NONE, NONE, NONE));
        assertThrows(IllegalArgumentException.class, () ->
                new AgentDescriptor("test-v1", "input-v1", "actions-v1", Optional.of(" "), WEIGHTS, NONE));
    }

    @Test
    void weightsAndVersionAreRequiredTogether() {
        assertThrows(IllegalArgumentException.class, () ->
                new AgentDescriptor("test-v1", "input-v1", "actions-v1", VERSION, NONE, NONE));
        assertThrows(IllegalArgumentException.class, () ->
                new AgentDescriptor("test-v1", "input-v1", "actions-v1", NONE, WEIGHTS, NONE));
    }

    @Test
    void rejectsInvalidSha256ForWeightsAndParameters() {
        for (String invalid : new String[] {"", "0".repeat(63), "1".repeat(65), "g".repeat(64)}) {
            var hash = Optional.of(invalid);
            assertThrows(IllegalArgumentException.class, () ->
                    new AgentDescriptor("test-v1", "input-v1", "actions-v1", VERSION, hash, NONE));
            assertThrows(IllegalArgumentException.class, () ->
                    new AgentDescriptor("test-v1", "input-v1", "actions-v1", NONE, NONE, hash));
        }
    }
}
