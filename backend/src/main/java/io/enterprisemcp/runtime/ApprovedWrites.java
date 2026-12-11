package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

    String timeline(View view, String key, BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        return ledger.timeline(view, key, receiptSchema);
    }

    JsonNode submit(View view, Operation operation, Tool tool, JsonNode arguments) {
        var request = ledger.reserve(view, operation, tool, arguments, false).request();
        return summary(request, arguments.path("asset_id").textValue());
    }

    JsonNode withdraw(View view, String key, String tool, String asset, BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        return summary(ledger.withdraw(view, key, tool, asset, receiptSchema), asset);
    }

    JsonNode requestReconciliation(View view, String key, String tool, String asset,
                                   BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        var request = ledger.requestReconciliation(view, key, tool, asset, receiptSchema);
        var result = summary(request, asset).put("reconciliation_requested_at", request.reconciliationRequestedAt().toString());
        if (request.reconciliation() != null) {
            result.put("reconciliation", request.reconciliation().name());
        }
        return result;
    }

    private ObjectNode summary(WriteRequest request, String asset) {
        return JsonNodeFactory.instance.objectNode().put("id", request.id()).put("tool", request.tool())
                .put("asset", asset).put("state", request.state().name());
    }

    JsonNode invoke(View view, Operation operation, Tool tool, JsonNode arguments) {
        var reservation = ledger.reserve(view, operation, tool, arguments, true);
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
                case WITHDRAWN -> status(409, "WRITE_WITHDRAWN", request, "The submitter withdrew the request.");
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
