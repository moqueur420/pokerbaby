package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.LegalActions;
import io.pokerbaby.engine.PlayerView;
import io.pokerbaby.engine.SeatChips;
import io.pokerbaby.engine.Street;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * One immutable evaluation request. Each preparation has its own identity, even
 * when the features and actions are equal. Only the features and action data
 * belong in the model input tensor.
 */
public final class ModelInput {
    /** Number of float32 values in hu-features-v1, excluding the mask. */
    public static final int HU_FEATURE_COUNT = 128;

    /**
     * Visible information before a decision, without a history header or transport metadata.
     * @param seat acting player
     * @param buttonSeat dealer position
     * @param config blinds in chips
     * @param startingStacks stacks before blinds
     * @param street current betting street
     * @param holeCards acting player's cards
     * @param board exposed community cards
     * @param stacks chips behind
     * @param streetBets amounts committed on this street
     * @param contributions total committed chips by seat
     * @param lastRaiseIncrement last full increment
     * @param history visible events in chronological order
     * @param legalActions legal moves and inclusive wager bounds
     */
    public record Features(int seat, int buttonSeat, GameConfig config, SeatChips startingStacks,
                           Street street, List<Card> holeCards, List<Card> board, SeatChips stacks,
                           SeatChips streetBets, SeatChips contributions, long lastRaiseIncrement,
                           List<HandEvent> history, LegalActions legalActions) {
        /** Detaches the visible events from the engine's shared, filtered history. */
        public Features {
            holeCards = List.copyOf(holeCards);
            board = List.copyOf(board);
            history = List.copyOf(history);
            for (HandEvent event : history) {
                boolean visible = switch (event) {
                    case HandEvent.DealHole hole -> hole.seat() == seat && hole.cards().equals(holeCards);
                    case HandEvent.DealBoard deal -> board.containsAll(deal.cards());
                    case HandEvent.PostBlind blind -> true;
                    case HandEvent.ActionTaken action -> true;
                    case HandEvent.ReturnUncalled refund -> false;
                    case HandEvent.Showdown showdown -> false;
                    case HandEvent.Payout payout -> false;
                };
                if (!visible) throw new IllegalArgumentException("Invalid event in pre-decision history");
            }
        }

        /**
         * Returns the current pot without double counting street bets.
         * @return total committed chips
         */
        public long pot() {
            return contributions.total();
        }
    }

    private final AgentDescriptor descriptor;
    private final Features features;
    private final float[] x;
    private final List<Optional<Action>> actions;
    private final List<Boolean> mask;

    /**
     * Extracts the same visible data for a direct strategy without creating
     * artificial model predictions or a discrete action grid.
     * @param view current actor's pre-action view
     * @return detached position without run or player identifiers
     */
    public static Features observe(PlayerView view) {
        if (view.isComplete() || !view.isMyTurn()) {
            throw new IllegalArgumentException("Expected a pending decision for the viewer");
        }
        return new Features(view.seat(), view.buttonSeat(), view.config(), view.history().header().startingStacks(),
                view.street(), view.holeCards(), view.board(), view.stacks(), view.streetBets(), view.contributions(),
                view.lastRaiseIncrement(), view.history().events(), view.legalActions());
    }

    ModelInput(AgentDescriptor descriptor, PlayerView view) {
        this.descriptor = descriptor;
        features = observe(view);
        boolean hu = ModelAdapter.HU_FEATURES_VERSION.equals(descriptor.observationVersion());
        x = hu ? HeadsUpFeatures.encode(features) : null;
        actions = options(features, hu);
        mask = actions.stream().map(Optional::isPresent).toList();
        if (!mask.contains(true)) {
            throw new IllegalArgumentException("No legal model action");
        }
    }

    private static List<Optional<Action>> options(Features position, boolean potGrid) {
        var legal = position.legalActions();
        int size = potGrid ? 8 : 5;
        var moves = new ArrayList<Optional<Action>>(size);
        moves.add(legal.canFold() ? Optional.of(Action.fold()) : Optional.empty());
        moves.add(legal.canCheck() ? Optional.of(Action.check()) : Optional.empty());
        moves.add(legal.canCall() ? Optional.of(Action.call()) : Optional.empty());
        var range = legal.bet().or(legal::raise).orElse(null);
        if (range == null) {
            while (moves.size() < size) moves.add(Optional.empty());
        } else {
            long previous = range.minTo();
            moves.add(wager(legal, previous));
            if (potGrid) {
                long called = position.streetBets().get(position.seat()) + legal.callAmount();
                long pot = position.pot() + legal.callAmount();
                // Street totals are nondecreasing. Keep only the first index at each size.
                for (int d = 3; d >= 1; d--) {
                    long to = Math.clamp(called + (pot + d / 2) / d, range.minTo(), range.maxTo());
                    moves.add(to == previous ? Optional.empty() : wager(legal, to));
                    previous = to;
                }
            }
            moves.add(previous == range.maxTo() ? Optional.empty() : wager(legal, range.maxTo()));
        }
        return List.copyOf(moves);
    }

    private static Optional<Action> wager(LegalActions legal, long to) {
        return Optional.of(legal.canBet() ? Action.betTo(to) : Action.raiseTo(to));
    }

    /**
     * Identifies the requested versions separately from the features.
     * @return expected strategy, schema and weights
     */
    public AgentDescriptor descriptor() {
        return descriptor;
    }

    /**
     * Returns the isolated observation.
     * @return visible game features
     */
    public Features features() {
        return features;
    }

    /**
     * Copies the cached hu-features-v1 vector, in acting-player-first order.
     * @return an independent copy of the 128 values
     * @throws IllegalStateException if the request uses the legacy P0 schema
     */
    public float[] x() {
        if (x == null) throw new IllegalStateException("No tensor for " + descriptor.observationVersion());
        return x.clone();
    }

    /**
     * Lists the five P0 or eight P1 actions in their versioned index order.
     * @return immutable mapping with empty entries for forbidden or duplicate moves
     */
    public List<Optional<Action>> actions() {
        return actions;
    }

    /**
     * Indicates which indices may be selected.
     * @return immutable mask in the same order as {@link #actions()}
     */
    public List<Boolean> mask() {
        return mask;
    }

    /**
     * Looks up the engine action for an enabled model index.
     * @param index zero-based model action
     * @return action with the exact street total for a wager
     * @throws IllegalArgumentException for an unknown or disabled index
     */
    public Action action(int index) {
        if (index < 0 || index >= mask.size() || !mask.get(index)) {
            throw new IllegalArgumentException("Disabled or unknown action index: " + index);
        }
        return actions.get(index).orElseThrow();
    }
}
