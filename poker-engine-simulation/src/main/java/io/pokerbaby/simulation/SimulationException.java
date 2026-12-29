package io.pokerbaby.simulation;

import io.pokerbaby.engine.ReplayException;
import io.pokerbaby.engine.json.HistoryFormatException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** An application failure with a stable exit code and optional PB1 coordinates. */
public final class SimulationException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    /** Exit code.
     * @serial Application exit status.
     */
    private final int code;
    /** Unit index.
     * @serial Zero-based unit or null.
     */
    private final Long unit;
    /** Side of a pair.
     * @serial Pair leg or null.
     */
    private final Integer leg;
    /** Hand number within the unit.
     * @serial Hand index or null.
     */
    private final Long hand;
    /** Failed turn.
     * @serial Decision index or null.
     */
    private final Integer decision;
    /** Acting player.
     * @serial Logical player or null.
     */
    private final String actor;
    /** Agent version.
     * @serial Strategy identifier or null.
     */
    private final String agentId;

    SimulationException(int code, String message, Throwable cause) {
        this(code, message, cause, null, null, null, null, null, null);
    }

    SimulationException(int code, String message, Throwable cause, Long unit, Integer leg,
                        Long hand, Integer decision, String actor, String agentId) {
        super(message, cause);
        this.code = code;
        this.unit = unit;
        this.leg = leg;
        this.hand = hand;
        this.decision = decision;
        this.actor = actor;
        this.agentId = agentId;
    }

    /**
     * Returns the exit status defined in the simulation CLI contract.
     * @return error code
     */
    public int code() {
        return code;
    }

    /**
     * Describes a failure at the boundary of a simulation, including known PB1 coordinates.
     * @return the cause and any affected unit, leg, hand, decision and actor
     */
    public String description() {
        var text = new StringBuilder(getMessage());
        if (unit != null) text.append(" unit=").append(unit);
        if (leg != null) text.append(" leg=").append(leg);
        if (hand != null) text.append(" handIndex=").append(hand);
        if (decision != null) text.append(" decisionIndex=").append(decision);
        if (actor != null) text.append(" actor=").append(actor);
        if (agentId != null) text.append(" agentId=").append(agentId);
        return text.toString();
    }

    Map<String, Object> diagnostic(String revision) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("code", code);
        fields.put("message", getMessage());
        fields.put("unit", unit);
        fields.put("leg", leg);
        fields.put("handIndex", hand);
        fields.put("decisionIndex", decision);
        fields.put("actor", actor);
        fields.put("agentId", agentId);
        fields.put("eventNumber", eventNumber());
        fields.put("revision", revision);
        return fields;
    }

    private Integer eventNumber() {
        if (getCause() instanceof HistoryFormatException e && e.eventNumber().isPresent()) {
            return e.eventNumber().getAsInt();
        }
        if (getCause() instanceof ReplayException e) return e.eventNumber();
        return null;
    }

    static SimulationException failure(Exception error) {
        if (error instanceof SimulationException failure) return failure;
        if (error instanceof IOException io) return io(io);
        return new SimulationException(4, "Simulation failed: " + error.getClass().getSimpleName(), error);
    }

    static SimulationException io(IOException cause) {
        return io(cause, null, null, null);
    }

    static SimulationException io(IOException cause, Long unit, Integer leg, Long hand) {
        boolean interrupted = Thread.currentThread().isInterrupted();
        String message = interrupted ? "Interrupted"
                : "I/O error (" + cause.getClass().getSimpleName() + "): " + cause.getMessage();
        return new SimulationException(interrupted ? 130 : 5, message, cause, unit, leg, hand, null, null, null);
    }

    static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new SimulationException(130, "Interrupted", null);
    }
}
