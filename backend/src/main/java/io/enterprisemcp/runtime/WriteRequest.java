package io.enterprisemcp.runtime;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;

public record WriteRequest(String cursor, String id, String subject, String tool, String operation, String releaseId,
                           long activationEpoch, long policyEpoch, String payloadHash, State state, String reviewer,
                           String reviewNote, String reconciledBy, Outcome reconciliation, String reconciliationNote,
                           Instant createdAt, Instant expiresAt, Instant updatedAt, Instant startedAt,
                           String connectionKey, long connectionEpoch, @JsonIgnore String employeeGrantId,
                           @JsonIgnore String employeePrincipal, String executionAccount, Instant reconciliationRequestedAt) {
    public enum State { PENDING, APPROVED, REJECTED, EXECUTING, SUCCEEDED, UNKNOWN, RECONCILED, EXPIRED, WITHDRAWN }
    public enum Outcome { APPLIED, NOT_APPLIED }

    static Instant executionCutoff(Instant now) {
        return now.minusSeconds(30);
    }

    State effectiveState(Instant now) {
        if ((state == State.PENDING || state == State.APPROVED) && !expiresAt.isAfter(now)) {
            return State.EXPIRED;
        }
        if (state == State.EXECUTING && !startedAt.isAfter(executionCutoff(now))) {
            return State.UNKNOWN;
        }
        return state;
    }

    WriteRequest at(Instant now) {
        return new WriteRequest(cursor, id, subject, tool, operation, releaseId, activationEpoch, policyEpoch, payloadHash,
                effectiveState(now), reviewer, reviewNote, reconciledBy, reconciliation, reconciliationNote,
                createdAt, expiresAt, updatedAt, startedAt, connectionKey, connectionEpoch,
                employeeGrantId, employeePrincipal, executionAccount, reconciliationRequestedAt);
    }
}
