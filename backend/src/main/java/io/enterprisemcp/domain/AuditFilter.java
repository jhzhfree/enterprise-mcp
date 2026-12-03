package io.enterprisemcp.domain;

import java.time.Instant;
import java.util.regex.Pattern;

public record AuditFilter(String service, String subject, String action, String result, String target,
                          String requestId, String releaseId, Instant from, Instant to) {
    private static final Instant MIN_TIME = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59.999999Z");
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]*");

    public void validate() {
        Checks.demand(service == null || Checks.slug(service), "Invalid service filter.");
        Checks.demand(subject == null || Checks.slug(subject), "Invalid subject filter.");
        Checks.demand(validCode(action, 36), "Invalid audit action filter.");
        Checks.demand(validCode(result, 40), "Invalid audit result filter.");
        Checks.demand(target == null || target.length() <= 220, "Audit target must fit within 220 characters.");
        Checks.demand(requestId == null || Checks.uuid(requestId), "Invalid request ID filter.");
        Checks.demand(releaseId == null || Checks.uuid(releaseId), "Invalid release ID filter.");
        Checks.demand(validTime(from) && validTime(to), "Audit timestamps are outside the supported range.");
        Checks.demand(from == null || to == null || from.isBefore(to), "Audit start time must precede the end time.");
    }

    private static boolean validCode(String value, int max) {
        return value == null || (value.length() <= max && CODE.matcher(value).matches());
    }

    private static boolean validTime(Instant value) {
        return value == null || (!value.isBefore(MIN_TIME) && !value.isAfter(MAX_TIME));
    }
}
