package io.pokerbaby.engine.json;

import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.regex.Pattern;

/** A schema, syntax or replay failure in one hand history. */
public final class HistoryFormatException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    private static final Pattern EVENT = Pattern.compile("^\\$\\.events\\[(\\d+)]");

    /** Stable machine-readable error codes. */
    public enum Code {
        /** Malformed UTF-8, JSON syntax or trailing content. */ INVALID_JSON,
        /** Unrecognized schema number. */ UNSUPPORTED_VERSION,
        /** A required key was absent. */ MISSING_FIELD,
        /** An object contained the same key twice. */ DUPLICATE_FIELD,
        /** A key is not part of this schema. */ UNKNOWN_FIELD,
        /** An event type is not part of this schema. */ UNKNOWN_EVENT,
        /** A field has the wrong type or value. */ INVALID_VALUE,
        /** Replay rejected an event or required another one. */ INVALID_HISTORY,
        /** A completed hand was requested for a valid prefix. */ INCOMPLETE_HAND
    }

    /** Machine-readable error code.
     * @serial Failure category.
     */
    private final Code code;
    /** Location of the error.
     * @serial Zero-based JSON path.
     */
    private final String path;
    /** Byte position.
     * @serial Position in the input, or -1 if unavailable.
     */
    private final long byteOffset;

    HistoryFormatException(Code code, String path, String reason) {
        this(code, path, reason, -1, null);
    }

    HistoryFormatException(Code code, String path, String reason, long byteOffset, Throwable cause) {
        super(code + " at " + path + (byteOffset < 0 ? "" : " (byte " + byteOffset + ")") + ": " + reason, cause);
        this.code = code;
        this.path = path;
        this.byteOffset = byteOffset;
    }

    /** Classifies the error.
     * @return stable failure category
     */
    public Code code() {
        return code;
    }

    /** Locates the error.
     * @return path from the root, with zero-based array indices
     */
    public String path() {
        return path;
    }

    /** Identifies an event error.
     * @return one-based offending or missing event, absent outside an event
     */
    public OptionalInt eventNumber() {
        var match = EVENT.matcher(path);
        return match.find() ? OptionalInt.of(Integer.parseInt(match.group(1)) + 1) : OptionalInt.empty();
    }

    /** Locates a parsing failure in the original UTF-8 input.
     * @return zero-based byte position for a parse error, when known
     */
    public OptionalLong byteOffset() {
        return byteOffset < 0 ? OptionalLong.empty() : OptionalLong.of(byteOffset);
    }
}
