package io.enterprisemcp.domain;

import java.util.regex.Pattern;

public final class Checks {
    private static final Pattern SLUG = Pattern.compile("[a-z][a-z0-9-]{2,62}");
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{1,63}");
    private static final Pattern ASSET = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern VERSION = Pattern.compile("(?:0|[1-9][0-9]{0,7})(?:\\.(?:0|[1-9][0-9]{0,7})){2}");

    private Checks() {}

    public static boolean slug(String value) { return value != null && SLUG.matcher(value).matches(); }
    public static boolean name(String value) { return value != null && NAME.matcher(value).matches(); }
    public static boolean asset(String value) { return value != null && ASSET.matcher(value).matches(); }
    public static boolean uuid(String value) { return value != null && UUID.matcher(value).matches(); }
    public static boolean version(String value) { return value != null && VERSION.matcher(value).matches(); }

    public static void text(String value, int max, String field) {
        demand(value != null && !value.isBlank() && value.length() <= max, field + " is required and must fit within " + max + " characters.");
    }

    public static void optionalText(String value, int max, String field) {
        demand(value == null || value.length() <= max, field + " exceeds " + max + " characters.");
    }

    public static void demand(boolean condition, String detail) {
        if (!condition) {
            throw Problem.invalid(detail);
        }
    }
}
