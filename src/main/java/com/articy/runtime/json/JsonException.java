package com.articy.runtime.json;

import java.io.IOException;

/**
 * Signals malformed JSON. Extends {@link IOException} so the loader's existing {@code throws
 * IOException} signatures and catch blocks did not have to change when Jackson was dropped.
 */
public class JsonException extends IOException {

    private static final long serialVersionUID = 1L;

    public JsonException(String message) {
        super(message);
    }

    public JsonException(String message, Throwable cause) {
        super(message);
        initCause(cause);
    }
}
