package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import io.enterprisemcp.domain.Models.Tool;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.OperationCatalog.Operation;
import io.enterprisemcp.runtime.RuntimeSnapshot.View;
import java.util.function.BiFunction;
import org.springframework.stereotype.Component;

@Component
class ApprovedWrites {
    private final WriteLedger ledger;
    private final RestExecutor rest;

    ApprovedWrites(WriteLedger ledger, RestExecutor rest) {
        this.ledger = ledger;
        this.rest = rest;
    }

    String status(View view, String key, BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        return ledger.status(view, key, receiptSchema);
    }

    JsonNode invoke(View view, Operation operation, Tool tool, JsonNode arguments) {
        var reservation = ledger.reserve(view, operation, tool, arguments);
        var request = reservation.request();
        if (reservation.previousResult() != null) {
            return reservation.previousResult();
        }
        if (reservation.approvedArguments() == null) {
            throw switch (request.state()) {
                case PENDING -> status(409, "WRITE_APPROVAL_REQUIRED", request, "Awaiting reviewer decision.");
                case REJECTED -> status(409, "WRITE_REJECTED", request, "The reviewer rejected the request.");
                case EXECUTING -> status(409, "WRITE_EXECUTING", request, "The operation is in progress.");
                case UNKNOWN -> unknown(request);
                case RECONCILED -> status(409, "WRITE_RECONCILED", request, "The operator recorded the external outcome.");
                case EXPIRED -> status(409, "WRITE_EXPIRED", request, "The approval window expired.");
                default -> new IllegalStateException("Unrecognized write workflow state");
            };
        }

        JsonNode result;
        try {
            result = rest.executeApproved(operation, view.actor(), reservation.approvedArguments(), tool.outputSchema(), request.id(),
                    reservation.execution());
        } catch (Problem failure) {
            ledger.complete(view, request, null);
            throw unknown(request);
        }
        ledger.complete(view, request, result);
        return result;
    }

    private static Problem unknown(WriteRequest request) {
        return status(502, "WRITE_OUTCOME_UNKNOWN", request, "Check the external outcome before proceeding.");
    }

    private static Problem status(int status, String code, WriteRequest request, String message) {
        return new Problem(status, code, message + " Request " + request.id() + ".", request.id());
    }
}
