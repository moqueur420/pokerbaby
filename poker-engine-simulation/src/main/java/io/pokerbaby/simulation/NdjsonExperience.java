package io.pokerbaby.simulation;

import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.LegalActions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Deterministic reference encoding, independent of delivery keys and worker order. */
record NdjsonExperience(boolean includeTensor) implements ExperienceSink {
    NdjsonExperience() {
        this(false);
    }

    private static Map<String, Object> key(String type, long unit, int leg, long hand) {
        var row = new LinkedHashMap<String, Object>();
        row.put("type", type);
        row.put("unit", unit);
        row.put("leg", leg);
        row.put("handIndex", hand);
        return row;
    }

    @Override public String decision(DecisionSample sample) {
        var row = key("decision", sample.unit(), sample.leg(), sample.handIndex());
        row.put("decisionIndex", sample.decisionIndex());
        row.put("player", sample.player());
        row.put("seat", sample.seat());
        row.put("agent", RunManifest.describe(sample.descriptor()));
        row.put("observation", observation(sample.observation()));
        row.put("action", action(sample.action()));
        sample.model().ifPresent(choice -> {
            var model = new LinkedHashMap<String, Object>();
            if (includeTensor) model.put("x", choice.input().x());
            model.put("mask", choice.input().mask());
            model.put("actions", choice.input().actions().stream()
                    .map(option -> option.map(NdjsonExperience::action).orElse(null)).toList());
            model.put("index", choice.index());
            choice.logProb().ifPresent(value -> model.put("logProb", value));
            choice.value().ifPresent(value -> model.put("value", value));
            row.put("model", model);
        });
        return Json.encode(row);
    }

    @Override public String handEnd(HandEnd end) {
        var row = key("end", end.unit(), end.leg(), end.handIndex());
        row.put("seatA", end.seatA());
        row.put("seatB", end.seatB());
        row.put("initialStacks", end.initialStacks().values());
        row.put("finalStacks", end.finalStacks().values());
        row.put("bigBlind", end.bigBlind());
        row.put("netA", end.netA());
        row.put("netB", end.netB());
        row.put("complete", end.complete());
        return Json.encode(row);
    }

    private static Map<String, Object> observation(ModelInput.Features view) {
        var input = new LinkedHashMap<String, Object>();
        input.put("seat", view.seat());
        input.put("buttonSeat", view.buttonSeat());
        input.put("smallBlind", view.config().smallBlind());
        input.put("bigBlind", view.config().bigBlind());
        input.put("startingStacks", view.startingStacks().values());
        input.put("street", view.street().name());
        input.put("holeCards", view.holeCards().stream().map(Object::toString).toList());
        input.put("board", view.board().stream().map(Object::toString).toList());
        input.put("stacks", view.stacks().values());
        input.put("pot", view.pot());
        input.put("streetBets", view.streetBets().values());
        input.put("contributions", view.contributions().values());
        input.put("lastRaiseIncrement", view.lastRaiseIncrement());
        input.put("history", view.history().stream().map(NdjsonExperience::event).toList());
        var legal = view.legalActions();
        var options = new LinkedHashMap<String, Object>();
        options.put("canFold", legal.canFold());
        options.put("canCheck", legal.canCheck());
        options.put("callAmount", legal.callAmount());
        legal.bet().ifPresent(range -> options.put("bet", bounds(range)));
        legal.raise().ifPresent(range -> options.put("raise", bounds(range)));
        input.put("legalActions", options);
        return input;
    }

    private static List<Long> bounds(LegalActions.BetRange range) {
        return List.of(range.minTo(), range.maxTo());
    }

    private static Map<String, Object> action(Action action) {
        var move = new LinkedHashMap<String, Object>();
        move.put("type", action.type().name());
        action.to().ifPresent(to -> move.put("to", to));
        return move;
    }

    private static Map<String, Object> event(HandEvent event) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("type", event.type());
        switch (event) {
            case HandEvent.PostBlind blind -> {
                fields.put("seat", blind.seat());
                fields.put("amount", blind.amount());
            }
            case HandEvent.DealHole hole -> {
                fields.put("seat", hole.seat());
                fields.put("cards", hole.cards().stream().map(Object::toString).toList());
            }
            case HandEvent.DealBoard board -> {
                fields.put("street", board.street().name());
                fields.put("cards", board.cards().stream().map(Object::toString).toList());
            }
            case HandEvent.ActionTaken move -> {
                fields.put("seat", move.seat());
                fields.put("action", action(move.action()));
            }
            default -> throw new IllegalArgumentException("Invalid pre-action event");
        }
        return fields;
    }
}
