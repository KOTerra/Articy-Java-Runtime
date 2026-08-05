package com.articy.runtime.logic;

/**
 * Signals a malformed or unevaluatable Expresso script.
 *
 * <p>Unchecked because {@link ExpressoEngine} deliberately catches {@code Throwable} around every
 * evaluation and degrades (a failing condition reads as {@code false}, a failing instruction is
 * skipped). Authors get a log line rather than a crashed dialogue.
 */
public class ExpressoException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ExpressoException(String message) {
        super(message);
    }

    public ExpressoException(String message, Throwable cause) {
        super(message, cause);
    }
}
