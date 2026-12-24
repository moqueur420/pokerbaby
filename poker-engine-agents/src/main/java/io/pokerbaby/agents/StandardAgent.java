package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.ActionType;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.HandCategory;
import io.pokerbaby.engine.HandEvaluator;
import io.pokerbaby.engine.LegalActions;
import io.pokerbaby.engine.LegalActions.BetRange;
import io.pokerbaby.engine.PlayerView;
import io.pokerbaby.engine.Rank;
import io.pokerbaby.engine.Street;

import java.util.ArrayList;
import java.util.random.RandomGenerator;

/** A separate player per seat, sharing only a stateless decision function. */
final class StandardAgent implements PokerAgent {
    private final PokerAgent strategy;

    private StandardAgent(PokerAgent strategy) {
        this.strategy = strategy;
    }

    static void registerAll(AgentRegistry registry) {
        registry.register(factory("calling-v1", (view, random) -> checkOrCall(view.legalActions())));
        registry.register(factory("random-v1", StandardAgent::randomAction));
        registry.register(factory("tight-v1", StandardAgent::tight));
        registry.register(factory("aggressive-v1", StandardAgent::aggressive));
        registry.register(factory("heuristic-v1", StandardAgent::heuristic));
    }

    private static AgentFactory factory(String id, PokerAgent strategy) {
        return new AgentFactory.Direct(AgentDescriptor.standard(id), () -> new StandardAgent(strategy));
    }

    @Override
    public Action decide(PlayerView observation, RandomGenerator random) {
        if (!observation.isMyTurn()) {
            throw new IllegalArgumentException("Expected the acting player's view");
        }
        return strategy.decide(observation, random);
    }

    private static Action checkOrCall(LegalActions legal) {
        return legal.canCheck() ? Action.check() : Action.call();
    }

    private static Action randomAction(PlayerView view, RandomGenerator random) {
        LegalActions legal = view.legalActions();
        // This order is part of random-v1. LegalActions.types() has no iteration order.
        var types = new ArrayList<ActionType>(3);
        if (legal.canFold()) types.add(ActionType.FOLD);
        if (legal.canCheck()) types.add(ActionType.CHECK);
        if (legal.canCall()) types.add(ActionType.CALL);
        if (legal.canBet()) types.add(ActionType.BET);
        if (legal.canRaise()) types.add(ActionType.RAISE);

        return switch (types.get(random.nextInt(types.size()))) {
            case FOLD -> Action.fold();
            case CHECK -> Action.check();
            case CALL -> Action.call();
            case BET -> Action.betTo(randomTotal(legal.bet().orElseThrow(), random));
            case RAISE -> Action.raiseTo(randomTotal(legal.raise().orElseThrow(), random));
        };
    }

    private static long randomTotal(BetRange range, RandomGenerator random) {
        return range.minTo() == range.maxTo() ? range.minTo()
                : random.nextLong(range.minTo(), range.maxTo() + 1);
    }

    private static Action tight(PlayerView view, RandomGenerator random) {
        LegalActions legal = view.legalActions();
        if (legal.canCheck()) return Action.check();

        if (view.street() == Street.PREFLOP) {
            Rank first = view.holeCards().getFirst().rank();
            Rank second = view.holeCards().getLast().rank();
            boolean bothHigh = first.value() >= Rank.TEN.value() && second.value() >= Rank.TEN.value();
            return first == second || bothHigh ? Action.call() : Action.fold();
        }

        var cards = new ArrayList<Card>(7);
        cards.addAll(view.holeCards());
        cards.addAll(view.board());
        return HandEvaluator.evaluate(cards).category() == HandCategory.HIGH_CARD ? Action.fold() : Action.call();
    }

    private static Action aggressive(PlayerView view, RandomGenerator random) {
        LegalActions legal = view.legalActions();
        if ((legal.canBet() || legal.canRaise()) && random.nextInt(100) < 70) {
            return legal.canBet() ? Action.betTo(legal.bet().orElseThrow().minTo())
                    : Action.raiseTo(legal.raise().orElseThrow().minTo());
        }
        return checkOrCall(legal);
    }

    private static Action heuristic(PlayerView view, RandomGenerator random) {
        LegalActions legal = view.legalActions();
        double roll = random.nextDouble();
        if (legal.canFold() && legal.callAmount() > 3 * view.config().bigBlind() && roll < 0.18) {
            return Action.fold();
        }
        if (legal.canRaise() && roll > 0.88) {
            return Action.raiseTo(legal.raise().orElseThrow().minTo());
        }
        if (legal.canBet() && roll > 0.58) {
            BetRange range = legal.bet().orElseThrow();
            return Action.betTo(Math.clamp(view.pot() / 2, range.minTo(), range.maxTo()));
        }
        return checkOrCall(legal);
    }
}
