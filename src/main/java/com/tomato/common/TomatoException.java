package com.tomato.common;

import java.util.Map;

public class TomatoException extends RuntimeException {

    private final ErrorCode code;
    private final Map<String, Object> details;

    public TomatoException(ErrorCode code, String message) {
        this(code, message, Map.of());
    }

    public TomatoException(ErrorCode code, String message, Map<String, Object> details) {
        super(message);
        this.code = code;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public ErrorCode code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }
}
