package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.PokerAgent;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.PlayerView;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.random.RandomGenerator;

import static io.pokerbaby.simulation.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class ActionLimitTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void oneHundredThousandActionsMayFinishButNeverOpenAnExtraTurn(boolean foldAtLimit) throws IOException {
        var config = config(settings("pairs", Map.of("mode", "independent", "units", 1, "agentA", "raiser",
                "agentB", "raiser", "stacks", List.of(20_000_000, 20_000_000))));
        var calls = new AtomicInteger();
        var registry = new AgentRegistry();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("raiser"), () -> new PokerAgent() {
            @Override
            public Action decide(PlayerView view, RandomGenerator random) {
                if (calls.incrementAndGet() == 100_000 && foldAtLimit) return Action.fold();
                return Action.raiseTo(view.legalActions().raise().orElseThrow().minTo());
            }
        }));
        var player = new UnitPlayer(config, registry);
        var summary = new Summary();
        if (foldAtLimit) {
            player.play(0, summary, (k, h) -> assertEquals(100_000, summary.decisions));
            assertEquals(1, summary.hands);
        } else {
            var failure = assertThrows(SimulationException.class,
                    () -> player.play(0, summary, (k, h) -> fail()));
            assertEquals(4, failure.code());
            assertEquals("ACTION_LIMIT", failure.getMessage());
            assertEquals(100_000, failure.diagnostic("test").get("decisionIndex"));
            assertEquals(0, summary.hands);
        }
        assertEquals(100_000, calls.get());
    }
}
