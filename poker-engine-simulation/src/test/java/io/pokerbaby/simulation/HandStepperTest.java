package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.agents.ModelOutput;
import io.pokerbaby.agents.SinglePositionEvaluator;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static io.pokerbaby.simulation.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class HandStepperTest {
    private static final AgentDescriptor MODEL = new AgentDescriptor("policy", ModelAdapter.OBSERVATION_VERSION,
            ModelAdapter.ACTION_VERSION, Optional.of("v1"), Optional.of("1".repeat(64)), Optional.empty());
    private static final SinglePositionEvaluator EVALUATOR = HandStepperTest::policy;

    @TempDir Path temp;

    // Always check or call. A policy consumes one nextDouble even with a single enabled weight.
    private static ModelOutput policy(ModelInput input) {
        boolean check = input.features().legalActions().canCheck();
        return new ModelOutput.Policy(input, MODEL, List.of(0d, check ? 1d : 0d, check ? 0d : 1d, 0d, 0d),
                OptionalDouble.empty());
    }

    private static AgentRegistry models() {
        var registry = new AgentRegistry();
        registry.register(new AgentFactory.Model(MODEL, () -> EVALUATOR));
        return registry;
    }

    private static HandStepper modelHand(Pb1.Streams streams) {
        var state = HandEngine.start(GameConfig.DEFAULT, new HandMeta("paired-0-0-0", List.of("A", "B")),
                SeatChips.of(10000, 10000), 0, Deck.shuffled(42));
        var factory = new AgentFactory.Model(MODEL, () -> EVALUATOR);
        return new HandStepper(0, 0, 0, state, HandPlayers.create(factory, factory, 0, 0), streams);
    }

    @Test
    void waitingTableIsUnchangedWhileAnotherTablePlaysToCompletion() {
        var seeds = new Pb1(42, 17, -29);
        var delayed = seeds.streams();
        var immediate = seeds.streams();
        var ids = new HashSet<HandStepper.RequestId>();
        try (var a = modelHand(delayed); var b = modelHand(immediate)) {
            var pending = (HandStepper.Evaluation) a.current();
            var response = policy(pending.input());
            var expected = finish(b, ids, false);
            assertEquals(8, expected.decisions());
            assertSame(pending, a.current());
            assertTrue(ids.add(pending.requestId()));
            var next = a.respond(pending.requestId(), response);
            assertSame(next, a.current());
            assertEquals(3, assertThrows(SimulationException.class,
                    () -> a.respond(pending.requestId(), response)).code());
            assertSame(next, a.current());
            var actual = finish(a, ids, true);
            assertEquals(expected, actual);
            assertEquals(16, ids.size());
            for (var generator : List.of(delayed.a(), delayed.b())) {
                var control = new Random(generator == delayed.a() ? seeds.a() : seeds.b());
                for (int i = 0; i < 4; i++) control.nextDouble();
                long value = generator.nextLong();
                assertEquals(control.nextLong(), value);
                assertEquals(generator == delayed.a() ? immediate.a().nextLong() : immediate.b().nextLong(), value);
            }
        }
    }

    private static HandStepper.Finished finish(HandStepper hand, HashSet<HandStepper.RequestId> ids,
                                               boolean external) {
        while (hand.current() instanceof HandStepper.Evaluation turn) {
            assertTrue(ids.add(turn.requestId()));
            var step = external ? hand.respond(turn.requestId(), policy(turn.input())) : hand.decide(turn.requestId());
            assertSame(step, hand.current());
        }
        return assertInstanceOf(HandStepper.Finished.class, hand.current());
    }

    @Test
    void wrongKeyOwnerVersionAndCancelledRequestsNeverSample() throws IOException {
        var config = Files.writeString(temp.resolve("config.json"), settings("pairs",
                Map.of("agentA", "policy", "agentB", "policy")));
        var streams = new Pb1(42, 17, -29).streams();
        var hand = modelHand(streams);
        var request = (HandStepper.Evaluation) hand.current();
        var input = request.input();
        var key = request.requestId();
        try (var other = SimulationRunner.startHand(config, 0, models())) {
            var foreign = (HandStepper.Evaluation) other.current();
            assertNotSame(key, foreign.requestId());
            assertThrows(SimulationException.class, () -> hand.respond(foreign.requestId(), policy(input)));
            assertThrows(SimulationException.class, () -> hand.respond(key, policy(foreign.input())));
            var wrongVersion = new ModelOutput.Selected(input, AgentDescriptor.standard("other"), 0,
                    OptionalDouble.empty(), OptionalDouble.empty());
            assertThrows(SimulationException.class, () -> hand.respond(key, wrongVersion));
            assertThrows(SimulationException.class, () -> hand.respond(key, null));
            assertSame(request, hand.current());
            assertSame(foreign, other.current());
        }
        hand.close();
        assertThrows(IllegalStateException.class, hand::current);
        assertThrows(SimulationException.class, () -> hand.respond(key, policy(input)));
        assertThrows(SimulationException.class, () -> hand.decide(key));
        try (var restarted = modelHand(new Pb1(42, 17, -29).streams())) {
            var fresh = (HandStepper.Evaluation) restarted.current();
            assertNotSame(key, fresh.requestId());
            assertThrows(SimulationException.class, () -> restarted.respond(key, policy(input)));
            assertSame(fresh, restarted.current());
        }
        assertEquals(new Random(17).nextLong(), streams.a().nextLong());
        assertEquals(new Random(-29).nextLong(), streams.b().nextLong());
    }

    @Test
    void disabledActionAbortsWithoutASubstitute() {
        try (var hand = modelHand(new Pb1(42, 1, 2).streams())) {
            var pending = (HandStepper.Evaluation) hand.current();
            var invalid = new ModelOutput.Selected(pending.input(), MODEL, 1, OptionalDouble.empty(),
                    OptionalDouble.empty());
            var failure = assertThrows(SimulationException.class, () -> hand.respond(pending.requestId(), invalid));
            assertEquals(3, failure.code());
            assertEquals(0, failure.diagnostic("test").get("decisionIndex"));
            assertThrows(IllegalStateException.class, hand::current);
        }
    }

    @Test
    void directAgentIsInvokedOnlyOnceUnderCompetingReplies() throws Exception {
        Path config = Files.writeString(temp.resolve("config.json"), settings("pairs", Map.of("agentA", "probe")));
        var calls = new AtomicInteger();
        var registry = AgentRegistry.standard();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("probe"), () -> (view, rng) -> {
            calls.incrementAndGet();
            return Action.fold();
        }));
        try (var hand = SimulationRunner.startHand(config, 0, registry);
             var pool = Executors.newFixedThreadPool(2)) {
            var turn = (HandStepper.Direct) hand.current();
            assertSame(turn, hand.current());
            assertTrue(turn.view().isMyTurn());
            assertEquals(0, calls.get());
            var go = new CountDownLatch(1);
            java.util.concurrent.Callable<Boolean> attempt = () -> {
                go.await();
                try {
                    var end = (HandStepper.Finished) hand.decide(turn.requestId());
                    assertEquals(1, end.decisions());
                    return true;
                } catch (SimulationException stale) {
                    assertEquals(3, stale.code());
                    return false;
                }
            };
            var one = pool.submit(attempt);
            var two = pool.submit(attempt);
            go.countDown();
            assertNotEquals(one.get(), two.get());
            assertEquals(1, calls.get());
            assertInstanceOf(HandStepper.Finished.class, hand.current());
            assertThrows(SimulationException.class, () -> hand.decide(turn.requestId()));
        }
    }

    @Test
    void externalEvaluatorNeedsNoLocalServiceAndImmediateDecisionsReuseOnePerPlayer() throws IOException {
        var config = Files.writeString(temp.resolve("model.json"),
                settings("pairs", Map.of("agentA", "policy", "agentB", "policy")));
        var local = new AtomicInteger();
        var registry = new AgentRegistry();
        registry.register(new AgentFactory.Model(MODEL, () -> {
            local.incrementAndGet();
            return EVALUATOR;
        }));
        try (var deferred = SimulationRunner.startHand(config, 0, registry);
             var immediate = SimulationRunner.startHand(config, 0, registry)) {
            var reference = finish(deferred, new HashSet<>(), true);
            assertEquals(0, local.get());
            assertEquals(reference, finish(immediate, new HashSet<>(), false));
            assertEquals(2, local.get());
        }
    }

    @Test
    void automaticHandOpensNoTurnEvenWithModels() throws IOException {
        var config = Files.writeString(temp.resolve("auto.json"), settings("match",
                Map.of("agentA", "policy", "agentB", "policy", "stacks", List.of(50, 100))));
        var registry = new AgentRegistry();
        registry.register(new AgentFactory.Model(MODEL, () -> fail("No local evaluator for an automatic hand")));
        try (var hand = SimulationRunner.startHand(config, 0, registry)) {
            var result = assertInstanceOf(HandStepper.Finished.class, hand.current());
            assertEquals(0, result.decisions());
            assertSame(result, hand.current());
            assertTrue(result.result().wasShowdown());
        }
    }
}
