package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.agents.ModelOutput;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandResult;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.IllegalActionException;
import io.pokerbaby.engine.PlayerView;

import java.util.Objects;
import java.util.Optional;

/**
 * One hand with at most one outstanding turn. The controller owns this object.
 * Only an {@link Evaluation} should be passed to an external evaluator.
 * The controller can suspend a hand by keeping its current step and advancing other hands.
 */
public final class HandStepper implements AutoCloseable {
    /** One turn or the final settlement. */
    public sealed interface Step permits Request, Finished {}

    /** A process-local delivery key. Object identity prevents reuse across runs. */
    public static final class RequestId {
        private RequestId() {}
    }

    /** A request bound to one table, seat and decision. */
    public sealed interface Request extends Step permits Direct, Evaluation {
        /**
         * Returns the unique delivery key.
         * @return the exact object to echo when advancing this hand
         */
        RequestId requestId();
    }

    /**
     * A pending turn for the registered synchronous agent.
     * @param requestId delivery key
     * @param descriptor fixed version of the acting agent
     * @param view observation limited to the acting player
     */
    public record Direct(RequestId requestId, AgentDescriptor descriptor, PlayerView view) implements Request {}

    /**
     * A pending model evaluation. Versions are available through the model input.
     * @param requestId delivery key, separate from the features
     * @param input prepared pre-action input
     */
    public record Evaluation(RequestId requestId, ModelInput input) implements Request {}

    /**
     * Final settlement for the controller. The full history contains private cards.
     * @param history completed history
     * @param result chip settlement
     * @param decisions number of applied actions
     */
    public record Finished(HandHistory history, HandResult result, int decisions) implements Step {}

    private final long unit;
    private final int leg;
    private final long hand;
    private final HandPlayers players;
    private final Pb1.Streams streams;
    private final ExperienceFile experience;
    private HandState state;
    private int decisions;
    private Step current;

    HandStepper(long unit, int leg, long hand, HandState state, HandPlayers players, Pb1.Streams streams) {
        this(unit, leg, hand, state, players, streams, null);
    }

    HandStepper(long unit, int leg, long hand, HandState state, HandPlayers players, Pb1.Streams streams,
                ExperienceFile experience) {
        this.experience = experience;
        this.unit = unit;
        this.leg = leg;
        this.hand = hand;
        this.state = state;
        this.players = players;
        this.streams = streams;
        current = next();
    }

    /**
     * Reads the current step without advancing or sampling any generator.
     * @return the same request until answered, or the final settlement
     * @throws IllegalStateException if the controller closed the hand
     */
    public synchronized Step current() {
        if (current == null) throw new IllegalStateException("No active hand");
        return current;
    }

    /**
     * Executes the registered strategy or its local single-position evaluator.
     * @param requestId key of the current request
     * @return next request or settlement
     * @throws SimulationException on a stale key, failed decision or illegal action
     */
    public synchronized Step decide(RequestId requestId) {
        return advance(require(requestId), null);
    }

    /**
     * Resolves a previously prepared model input using only the acting player's stream.
     * @param requestId key of the pending model evaluation
     * @param output model response bound to that input
     * @return next request or settlement
     * @throws SimulationException on stale, incompatible or illegal responses
     */
    public synchronized Step respond(RequestId requestId, ModelOutput output) {
        Request request = require(requestId);
        if (!(request instanceof Evaluation evaluation) || output == null
                || output.input() != evaluation.input()
                || !output.descriptor().equals(evaluation.input().descriptor())) {
            throw failure(3, "Incompatible model response", null);
        }
        return advance(request, output);
    }

    private Request require(RequestId key) {
        if (!(current instanceof Request request) || request.requestId() != key) {
            throw new SimulationException(3, "Stale or unknown requestId", null, unit, leg, hand, null, null, null);
        }
        return request;
    }

    private Step next() {
        if (state.isComplete()) return new Finished(state.history(), state.result().orElseThrow(), decisions);
        if (decisions == RunConfig.ACTION_LIMIT) throw failure(4, "ACTION_LIMIT", null);
        int seat = state.actingSeat().orElseThrow();
        var view = state.viewFor(seat);
        if (!view.isMyTurn() || !view.meta().playerId(seat).equals(seat == leg ? "A" : "B")) {
            throw failure(4, "Incorrect acting player", null);
        }
        var id = new RequestId();
        try {
            return switch (player()) {
                case HandPlayers.Direct direct -> new Direct(id, direct.descriptor(), view);
                case HandPlayers.Model model -> new Evaluation(id, model.adapter().prepare(view));
            };
        } catch (RuntimeException error) {
            throw failure(3, "Cannot prepare agent input", error);
        }
    }

    private Step advance(Request request, ModelOutput supplied) {
        // Consume before calling application code so a reentrant callback cannot take a second turn.
        current = null;
        SimulationException.checkInterrupted();
        int seat = state.actingSeat().orElseThrow();
        var random = seat == leg ? streams.a() : streams.b();
        var descriptor = player().descriptor();
        ModelInput.Features observation = null;
        ModelAdapter.Decision choice = null;
        Action action;
        try {
            if (player() instanceof HandPlayers.Model model) {
                var input = ((Evaluation) request).input();
                observation = input.features();
                var output = supplied == null ? model.evaluator().evaluate(input) : supplied;
                choice = model.adapter().resolve(input, output, random);
                action = choice.action();
            } else {
                var view = ((Direct) request).view();
                if (experience != null) observation = ModelInput.observe(view);
                var direct = (HandPlayers.Direct) player();
                action = Objects.requireNonNull(direct.agent().decide(view, random));
            }
        } catch (RuntimeException error) {
            throw failure(3, "Agent decision failed: " + error.getClass().getSimpleName(), error);
        }
        SimulationException.checkInterrupted();
        if (state == null) throw new SimulationException(130, "Hand cancelled", null);
        try {
            state = HandEngine.apply(state, seat, action);
        } catch (IllegalActionException rejected) {
            throw failure(3, "Illegal agent action: " + rejected.code(), rejected);
        } catch (RuntimeException error) {
            throw failure(4, "Hand transition failed", error);
        }
        if (experience != null) {
            experience.decision(new DecisionSample(unit, leg, hand, decisions, seat == leg ? "A" : "B",
                    seat, descriptor, observation, action, Optional.ofNullable(choice)));
        }
        decisions++;
        current = next();
        return current;
    }

    private HandPlayers.Player player() {
        // In all three modes the seat of logical player A equals the leg.
        return state.actingSeat().orElseThrow() == leg ? players.a() : players.b();
    }

    long unit() {
        return unit;
    }

    synchronized SimulationException evaluationFailure(String reason, Throwable cause) {
        return failure(3, reason, cause);
    }

    private SimulationException failure(int code, String message, Throwable cause) {
        if (state == null) return new SimulationException(130, "Hand cancelled", cause);
        String actor = state.actingSeat().orElseThrow() == leg ? "A" : "B";
        return new SimulationException(code, message, cause, unit, leg, hand, decisions, actor,
                player().descriptor().agentId());
    }

    /** Cancels any pending request. Responses received after this call cannot change the hand. */
    @Override public synchronized void close() {
        current = null;
        state = null;
    }
}
