package io.enterprisemcp.domain;

public final class Problem extends RuntimeException {
    private final int status;
    private final String code;

    public Problem(int status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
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
