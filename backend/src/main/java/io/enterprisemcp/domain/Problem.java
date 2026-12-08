package io.enterprisemcp.domain;

import java.util.Map;

public final class Problem extends RuntimeException {
    private final int status;
    private final String code;
    private final String writeRequestId;

    public Problem(int status, String code, String detail) {
        this(status, code, detail, null);
    }

    public Problem(int status, String code, String detail, String writeRequestId) {
        super(detail);
        this.status = status;
        this.code = code;
        this.writeRequestId = writeRequestId;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, String> toolStatus() {
        return writeRequestId == null ? Map.of("code", code)
                : Map.of("code", code, "write_request_id", writeRequestId);
    }

    public static Problem invalid(String detail) {
        return new Problem(422, "INVALID_CONFIGURATION", detail);
    }

    public static Problem input() {
        return new Problem(422, "INVALID_ARGUMENTS", "The arguments do not match the capability contract.");
    }

    public static Problem conflict(String detail) {
        return new Problem(409, "STATE_CONFLICT", detail);
    }

    public static Problem missing() {
        return new Problem(404, "NOT_FOUND", "The requested object is unavailable.");
    }

    public static Problem forbidden() {
        return new Problem(403, "FORBIDDEN", "This identity cannot perform the requested action.");
    }

    public static Problem unavailable() {
        return new Problem(404, "CAPABILITY_UNAVAILABLE", "The requested capability is unavailable.");
    }
}
