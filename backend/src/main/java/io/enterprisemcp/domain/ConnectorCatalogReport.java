package io.enterprisemcp.domain;

import java.util.List;

/** The portable output of the offline connector check. */
public record ConnectorCatalogReport(Boolean ok, Boolean writesEnabled, List<Entry> operations,
                                     List<Change> changes, List<Issue> issues) {
    public enum State { CHECKED, DISABLED_WRITE }
    public record Entry(int entry, String key, State state, List<String> tenants, String fingerprint) {}
    public record Change(String key, String change, List<String> previousTenants, List<String> currentTenants) {}
    public record Issue(String input, Integer entry, String key, String code, String message) {}
}
