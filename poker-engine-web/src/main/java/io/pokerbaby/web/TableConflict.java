package io.pokerbaby.web;

/** A rejected command that requires the client to read the current table. */
final class TableConflict extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    final String code;

    TableConflict(String code, String message) {
        super(message);
        this.code = code;
    }
}
