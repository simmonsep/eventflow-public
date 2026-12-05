package com.eventflow.diagnosis;

/**
 * A tool call that did not produce data.
 *
 * <p>The distinction between the kinds matters to the caller: {@link Kind#NOT_FOUND} is the answer
 * to "may I see this?" for a resource in another workspace, which is deliberately indistinguishable
 * from a resource that does not exist. {@link Kind#DENIED} means the name was not in the registry at
 * all — a model asking for {@code delete_everything} gets that, and it is recorded as an audit row.</p>
 */
public class ToolException extends RuntimeException {

    public enum Kind {
        NOT_FOUND,
        INVALID_ARGUMENT,
        DENIED
    }

    private final Kind kind;

    public ToolException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
