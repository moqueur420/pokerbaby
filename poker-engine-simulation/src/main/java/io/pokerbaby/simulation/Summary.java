package io.pokerbaby.simulation;

import io.pokerbaby.engine.HandResult;
import io.pokerbaby.engine.MatchState;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/** Block-local accumulator. RunConfig bounds the number of hands and actions. */
final class Summary {
    long units;
    long hands;
    long decisions;
    long zeroDecisionHands;
    long showdowns;
    long winsA;
    long winsB;
    long ties;
    BigInteger netA = BigInteger.ZERO;
    BigInteger netB = BigInteger.ZERO;
    long matchesWonA;
    long matchesWonB;
    long matchesLimited;

    void settled(HandResult result, int seatA, int actions) {
        hands++;
        decisions += actions;
        if (actions == 0) zeroDecisionHands++;
        if (result.wasShowdown()) showdowns++;
        if (result.isTie()) ties++;
        else if (result.winnerSeat().orElseThrow() == seatA) winsA++;
        else winsB++;
        netA = netA.add(delta(result, seatA));
        netB = netB.add(delta(result, 1 - seatA));
    }

    private static BigInteger delta(HandResult result, int seat) {
        return BigInteger.valueOf(result.finalStacks().get(seat) - result.header().startingStacks().get(seat));
    }

    void match(MatchState match) {
        if (!match.isOver()) matchesLimited++;
        else if (match.winnerSeat().orElseThrow() == 0) matchesWonA++;
        else matchesWonB++;
    }

    void validate(RunConfig config, long expectedUnits) {
        boolean validHands = switch (config.mode()) {
            case "match" -> hands >= units && hands <= units * config.maxHandsPerMatch();
            case "paired" -> hands == 2 * units;
            default -> hands == units;
        };
        if (units != expectedUnits || !validHands || winsA < 0 || winsB < 0 || ties < 0
                || winsA > hands || winsB > hands || ties > hands || winsA + winsB + ties != hands || showdowns < 0 || zeroDecisionHands < 0
                || decisions < hands - zeroDecisionHands || decisions > hands * RunConfig.ACTION_LIMIT
                || matchesWonA < 0 || matchesWonB < 0 || matchesLimited < 0
                || netA.add(netB).signum() != 0 || showdowns > hands || zeroDecisionHands > hands
                || matchesWonA > units || matchesWonB > units || matchesLimited > units
                || matchesWonA + matchesWonB + matchesLimited != (config.mode().equals("match") ? units : 0)) {
            throw new SimulationException(4, "Inconsistent summary", null);
        }
    }

    Map<String, Object> fields() {
        var values = new LinkedHashMap<String, Object>();
        values.put("units", units);
        values.put("hands", hands);
        values.put("decisions", decisions);
        values.put("zeroDecisionHands", zeroDecisionHands);
        values.put("showdowns", showdowns);
        values.put("winsA", winsA);
        values.put("winsB", winsB);
        values.put("ties", ties);
        values.put("netA", netA);
        values.put("netB", netB);
        values.put("matchesWonA", matchesWonA);
        values.put("matchesWonB", matchesWonB);
        values.put("matchesLimited", matchesLimited);
        return values;
    }

    static Summary from(Map<String, Object> values) {
        var summary = new Summary();
        summary.units = Json.number(values, "units");
        summary.hands = Json.number(values, "hands");
        summary.decisions = Json.number(values, "decisions");
        summary.zeroDecisionHands = Json.number(values, "zeroDecisionHands");
        summary.showdowns = Json.number(values, "showdowns");
        summary.winsA = Json.number(values, "winsA");
        summary.winsB = Json.number(values, "winsB");
        summary.ties = Json.number(values, "ties");
        if (!(values.get("netA") instanceof BigInteger a) || !(values.get("netB") instanceof BigInteger b)) {
            throw new IllegalArgumentException("Invalid chip totals");
        }
        summary.netA = a;
        summary.netB = b;
        summary.matchesWonA = Json.number(values, "matchesWonA");
        summary.matchesWonB = Json.number(values, "matchesWonB");
        summary.matchesLimited = Json.number(values, "matchesLimited");
        if (!values.keySet().equals(summary.fields().keySet())) throw new IllegalArgumentException("Summary fields");
        return summary;
    }

    void merge(Summary block) {
        units += block.units;
        hands += block.hands;
        decisions += block.decisions;
        zeroDecisionHands += block.zeroDecisionHands;
        showdowns += block.showdowns;
        winsA += block.winsA;
        winsB += block.winsB;
        ties += block.ties;
        netA = netA.add(block.netA);
        netB = netB.add(block.netB);
        matchesWonA += block.matchesWonA;
        matchesWonB += block.matchesWonB;
        matchesLimited += block.matchesLimited;
    }
}
