package io.enterprisemcp.runtime;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.*;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.OperationCatalog.Operation;
import io.enterprisemcp.runtime.RuntimeSnapshot.View;
import io.enterprisemcp.runtime.WriteRequest.Outcome;
import io.enterprisemcp.runtime.WriteRequest.State;
import io.enterprisemcp.store.PublisherStore;
import io.enterprisemcp.store.PublisherStore.ServicePointer;
import io.enterprisemcp.store.PublisherStore.WriteAuditEntry;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WriteLedger {
    private static final String ARGUMENTS = "arguments";
    private static final String RESULT = "result";

    public record Detail(WriteRequest request, JsonNode arguments) {}
    public record Reference(String service, String approvalId) {}
    record Status(String id, String tool, String asset, String state, Outcome reconciliation, JsonNode receipt,
                  @JsonProperty("expires_at") String expiresAt,
                  @JsonProperty("reconciliation_requested_at") String reconciliationRequestedAt) {}
    private record TimelineEvent(String event, String at) {}
    private record Timeline(String id, String tool, String asset, List<TimelineEvent> events) {}
    private record AuthorizedWrite(WriteRequest request, String asset, JsonNode schema) {}
    record Reservation(WriteRequest request, JsonNode approvedArguments, JsonNode previousResult,
                       EmployeeAccounts.Execution execution) {}
    public enum Queue { REVIEW, RECONCILE }
    public record QueueItem(String service, WriteRequest request) {}

    private final WriteRequestStore requests;
    private final PublisherStore store;
    private final WritePayloads payloads;
    private final JsonSupport json;
    private final Clock clock;
    private final BusinessConnections connections;
    private final OperationCatalog catalog;
    private final EmployeeAccounts accounts;
    private final int approvalTtlSeconds;

    WriteLedger(WriteRequestStore requests, PublisherStore store, WritePayloads payloads, JsonSupport json, Clock clock,
                BusinessConnections connections, OperationCatalog catalog, EmployeeAccounts accounts,
                @Value("${EMP_WRITE_APPROVAL_TTL_SECONDS:900}") int approvalTtlSeconds) {
        if (approvalTtlSeconds < 60 || approvalTtlSeconds > 86_400) {
            throw new IllegalArgumentException("EMP_WRITE_APPROVAL_TTL_SECONDS must be between 60 and 86400.");
        }
        this.requests = requests;
        this.store = store;
        this.payloads = payloads;
        this.json = json;
        this.clock = clock;
        this.connections = connections;
        this.catalog = catalog;
        this.accounts = accounts;
        this.approvalTtlSeconds = approvalTtlSeconds;
    }

    @Transactional
    public Reservation reserve(View view, Operation operation, Tool tool, JsonNode arguments, boolean executeApproved) {
        payloads.requireEnabled();
        String key = arguments.path("request_key").textValue();
        if (!Checks.uuid(key)) {
            throw Problem.input();
        }
        requireCurrent(view.pointer(), store.lockPointer(view.tenant(), view.slug()));
        if (!store.activeAgent(view.tenant(), view.actor().subject())) {
            throw Problem.unavailable();
        }
        String connectionKey = operation.connectionKey();
        var connectionState = connections.state(view.tenant(), connectionKey, true);
        if (!connectionState.enabled()) {
            throw Problem.unavailable();
        }
        String hash = json.hash(arguments);
        String asset = arguments.path("asset_id").textValue();
        var stored = requests.byKey(view.tenant(), view.slug(), view.actor().subject(), key, true);
        if (stored == null) {
            var execution = operation.delegated() ? accounts.resolve(view.request(), connectionKey, asset, true) : null;
            String grantId = execution == null ? null : execution.id();
            if (requests.pendingCount(view.tenant(), view.slug(), view.actor().subject(), connectionKey,
                    connectionState.epoch(), grantId) >= 100) {
                throw new Problem(429, "WRITE_QUEUE_LIMIT", "This Agent has too many pending write requests.");
            }
            String id = payloads.operationId(view.tenant(), view.slug(), view.actor().subject(), key);
            requests.insert(view.tenant(), view.slug(), view.actor().subject(), id, tool.key(), tool.operation(), key,
                    view.releaseId(), view.pointer().activationEpoch(), view.pointer().policyEpoch(), hash,
                    payloads.seal(view.tenant(), view.slug(), id, ARGUMENTS, arguments), clock.instant().plusSeconds(approvalTtlSeconds),
                    connectionKey, connectionState.epoch(), grantId,
                    execution == null ? null : json.hash(view.request().workload()), execution == null ? null : execution.account());
            WriteRequest created = requests.get(view.tenant(), view.slug(), id, false).request();
            audit(view.request(), view.slug(), created, "WRITE_REQUEST", "PENDING");
            return new Reservation(created, null, null, null);
        }
        WriteRequest request = stored.request().at(clock.instant());
        requireEmployeeOwner(view, request);
        if (!request.payloadHash().equals(hash) || !request.tool().equals(tool.key()) || !request.operation().equals(tool.operation())) {
            throw new Problem(409, "WRITE_KEY_CONFLICT", "The request key belongs to a different write request.");
        }
        requireCurrent(request, view.pointer());
        if (!Objects.equals(request.connectionKey(), connectionKey)
                || ((request.state() == State.PENDING || request.state() == State.APPROVED)
                        && (!sameConnectionEpoch(request, connectionState)
                                || !accounts.matches(view.request(), request, asset, true)))) {
            throw stale();
        }
        if (!executeApproved) {
            return new Reservation(request, null, null, null);
        }
        if (request.state() == State.APPROVED) {
            var execution = operation.delegated() ? accounts.resolve(view.request(), connectionKey, asset, true) : null;
            JsonNode approved = payloads.open(view.tenant(), view.slug(), request.id(), ARGUMENTS, stored.arguments());
            if (!hash.equals(json.hash(approved))) {
                throw new Problem(503, "WRITE_DATA_UNAVAILABLE", "The approved parameters did not match the request.");
            }
            requests.begin(view.tenant(), view.slug(), request.id());
            audit(view.request(), view.slug(), request, "WRITE_EXECUTE", "STARTED");
            if (execution != null) {
                store.audit(view.request(), view.slug(), request.releaseId(), "MCP_EXECUTION_ACCOUNT",
                        request.connectionKey() + "/" + execution.account(), "STARTED", 0);
            }
            return new Reservation(request, approved, null, execution);
        }
        JsonNode previous = request.state() == State.SUCCEEDED
                ? payloads.open(view.tenant(), view.slug(), request.id(), RESULT, stored.result()) : null;
        return new Reservation(request, null, previous, null);
    }

    String status(View view, String key, BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        if (!Checks.uuid(key)) {
            throw Problem.unavailable();
        }
        var stored = requests.byKey(view.tenant(), view.slug(), view.actor().subject(), key, false);
        var authorized = authorize(view, stored, receiptSchema);
        WriteRequest request = authorized.request();
        String asset = authorized.asset();
        String state = request.state().name();
        if ((request.state() == State.PENDING || request.state() == State.APPROVED)
                && (!matches(request, view.pointer())
                        || !sameConnectionEpoch(request, connections.state(view.tenant(), request.connectionKey(), false))
                        || !accounts.matches(view.request(), request, asset, false))) {
            state = "STALE";
        }
        JsonNode receipt = request.state() == State.SUCCEEDED
                ? payloads.open(view.tenant(), view.slug(), request.id(), RESULT, stored.result()) : null;
        if (receipt != null && !Contracts.conforms(authorized.schema(), receipt)) {
            receipt = null;
        }
        var requestedAt = request.reconciliationRequestedAt();
        return json.write(new Status(request.id(), request.tool(), asset, state, request.reconciliation(), receipt,
                request.expiresAt().toString(),
                requestedAt == null ? null : requestedAt.toString()));
    }

    @Transactional(readOnly = true)
    public String timeline(View view, String key, BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        if (!Checks.uuid(key)) {
            throw Problem.unavailable();
        }
        var stored = requests.byKey(view.tenant(), view.slug(), view.actor().subject(), key, false);
        var authorized = authorize(view, stored, receiptSchema);
        var request = authorized.request();
        var events = store.writeAuditEntries(view.tenant(), view.slug(), request.releaseId(), request.id()).stream()
                .map(WriteLedger::lifecycleEvent).filter(Objects::nonNull).toList();
        return json.write(new Timeline(request.id(), request.tool(), authorized.asset(), events));
    }

    private static TimelineEvent lifecycleEvent(WriteAuditEntry entry) {
        String event = switch (entry.action() + "/" + entry.result()) {
            case "WRITE_REQUEST/PENDING" -> "SUBMITTED";
            case "WRITE_REVIEW/APPROVED" -> "APPROVED";
            case "WRITE_REVIEW/REJECTED" -> "REJECTED";
            case "WRITE_EXECUTE/STARTED" -> "EXECUTION_STARTED";
            case "WRITE_EXECUTE/SUCCEEDED" -> "RECEIPT_RECORDED";
            case "WRITE_EXECUTE/UNKNOWN" -> "OUTCOME_UNKNOWN";
            case "WRITE_RECONCILE_REQUEST/REQUESTED" -> "RECONCILIATION_REQUESTED";
            case "WRITE_RECONCILE/APPLIED" -> "RECONCILED_APPLIED";
            case "WRITE_RECONCILE/NOT_APPLIED" -> "RECONCILED_NOT_APPLIED";
            case "WRITE_WITHDRAW/WITHDRAWN" -> "WITHDRAWN";
            default -> null;
        };
        return event == null ? null : new TimelineEvent(event, entry.createdAt().toString());
    }

    @Transactional
    public WriteRequest withdraw(View view, String key, String tool, String asset,
                                 BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        var request = lockOwnedWrite(view, key, tool, asset, receiptSchema);
        if (request.state() == State.WITHDRAWN) {
            return request;
        }
        if (request.state() != State.PENDING && request.state() != State.APPROVED) {
            throw new Problem(409, "WRITE_WITHDRAWAL_CONFLICT", "Only pending or approved requests can be withdrawn.");
        }
        requests.withdraw(view.tenant(), view.slug(), request.id());
        audit(view.request(), view.slug(), request, "WRITE_WITHDRAW", "WITHDRAWN");
        return requests.get(view.tenant(), view.slug(), request.id(), false).request();
    }

    @Transactional
    public WriteRequest requestReconciliation(View view, String key, String tool, String asset,
                                              BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        var request = lockOwnedWrite(view, key, tool, asset, receiptSchema);
        if (request.reconciliationRequestedAt() != null) {
            return request;
        }
        if (request.state() != State.UNKNOWN) {
            throw new Problem(409, "WRITE_RECONCILIATION_NOT_NEEDED", "Only an uncertain write can be flagged for reconciliation.");
        }
        requests.requestReconciliation(view.tenant(), view.slug(), request.id());
        audit(view.request(), view.slug(), request, "WRITE_RECONCILE_REQUEST", "REQUESTED");
        return requests.get(view.tenant(), view.slug(), request.id(), false).request().at(clock.instant());
    }

    private WriteRequest lockOwnedWrite(View view, String key, String tool, String asset,
                                       BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        if (!Checks.uuid(key) || !Checks.asset(asset)) {
            throw Problem.unavailable();
        }
        requireCurrent(view.pointer(), store.lockPointer(view.tenant(), view.slug()));
        if (!store.activeAgent(view.tenant(), view.actor().subject())) {
            throw Problem.unavailable();
        }
        var stored = requests.byKey(view.tenant(), view.slug(), view.actor().subject(), key, true);
        var authorized = authorize(view, stored, receiptSchema);
        WriteRequest request = authorized.request();
        if (!request.tool().equals(tool) || !authorized.asset().equals(asset)) {
            throw Problem.unavailable();
        }
        return request;
    }

    private AuthorizedWrite authorize(View view, WriteRequestStore.Stored stored,
                                      BiFunction<WriteRequest, String, JsonNode> receiptSchema) {
        if (stored == null) {
            throw Problem.unavailable();
        }
        payloads.requireEnabled();
        WriteRequest request = stored.request().at(clock.instant());
        requireEmployeeOwner(view, request);
        JsonNode arguments = payloads.open(view.tenant(), view.slug(), request.id(), ARGUMENTS, stored.arguments());
        String asset = arguments.path("asset_id").textValue();
        JsonNode schema = Checks.asset(asset) ? receiptSchema.apply(request, asset) : null;
        if (schema == null) {
            throw Problem.unavailable();
        }
        if (!request.payloadHash().equals(json.hash(arguments))) {
            throw new Problem(503, "WRITE_DATA_UNAVAILABLE", "The stored parameters did not match the request.");
        }
        return new AuthorizedWrite(request, asset, schema);
    }

    @Transactional
    public void complete(View view, WriteRequest request, JsonNode result) {
        byte[] encrypted = result == null ? null : payloads.seal(view.tenant(), view.slug(), request.id(), RESULT, result);
        State state = result == null ? State.UNKNOWN : State.SUCCEEDED;
        requests.complete(view.tenant(), view.slug(), request.id(), state, encrypted);
        audit(view.request(), view.slug(), request, "WRITE_EXECUTE", state.name());
    }

    public Page<WriteRequest> list(RequestContext actor, String service, long before, int limit) {
        Checks.demand(limit > 0 && limit <= 100 && before > 0, "Invalid write request page.");
        store.pointer(actor.actor().tenant(), service);
        List<WriteRequest> rows = requests.list(actor.actor().tenant(), service, before, limit + 1);
        List<WriteRequest> items = rows.subList(0, Math.min(limit, rows.size())).stream().map(row -> row.at(clock.instant())).toList();
        return new Page<>(items, rows.size() > limit ? items.getLast().cursor() : null);
    }

    public Page<QueueItem> queue(RequestContext request, Queue queue, String service, String approvalId,
                                boolean requestedOnly, long before, int limit) {
        request.actor().require(Role.REVIEWER);
        Checks.demand(queue != null && before > 0 && limit > 0 && limit <= 100, "Invalid write queue page.");
        Checks.demand(service == null || Checks.slug(service), "Invalid service filter.");
        Checks.demand(approvalId == null || Checks.uuid(approvalId), "Invalid approval ID filter.");
        Checks.demand(!requestedOnly || queue == Queue.RECONCILE, "Employee requests can only filter the reconciliation queue.");
        Instant asOf = clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<QueueItem> rows = requests.queue(request.actor().tenant(), queue, service, approvalId,
                requestedOnly, before, limit + 1, asOf);
        if (rows.size() <= limit) {
            return new Page<>(rows, null);
        }
        return new Page<>(rows.subList(0, limit), rows.get(limit - 1).request().cursor());
    }

    public Reference locate(RequestContext actor, String id) {
        actor.actor().require(Role.REVIEWER);
        return new Reference(requests.serviceFor(actor.actor().tenant(), id), id);
    }

    public Detail detail(RequestContext actor, String service, String id) {
        String tenant = actor.actor().tenant();
        var row = requests.get(tenant, service, id, false);
        // Only the business reviewer sees the proposed request data.
        JsonNode arguments = actor.actor().role() == Role.REVIEWER && payloadsAvailable(row.request())
                ? payloads.open(tenant, service, id, ARGUMENTS, row.arguments()) : null;
        return new Detail(row.request().at(clock.instant()), arguments);
    }

    @Transactional
    public WriteRequest decide(RequestContext actor, String service, String id, String hash, boolean approve, String note) {
        payloads.requireEnabled();
        actor.actor().require(Role.REVIEWER);
        Checks.text(note, 400, "Review note");
        String tenant = actor.actor().tenant();
        ServicePointer pointer = store.lockPointer(tenant, service);
        WriteRequest request = requests.get(tenant, service, id, true).request().at(clock.instant());
        if (request.state() != State.PENDING || !request.payloadHash().equals(hash)) {
            throw Problem.conflict("Only a matching pending write request can be reviewed.");
        }
        if (approve) {
            requireCurrent(request, pointer);
            if (request.connectionKey() != null) {
                var manifest = store.frozen(tenant, service, request.releaseId()).manifest();
                if (!catalog.matches(tenant, request.operation(), manifest.operationFingerprints().get(request.operation()))
                        || !sameConnectionEpoch(request, connections.state(tenant, request.connectionKey(), true))
                        || !accounts.reviewable(tenant, request, true)) {
                    throw stale();
                }
            }
            if (!store.activeAgent(tenant, request.subject())) {
                throw Problem.conflict("The submitting Agent is disabled.");
            }
        }
        State state = approve ? State.APPROVED : State.REJECTED;
        requests.decide(tenant, service, id, actor.actor().subject(), state, note);
        audit(actor, service, request, "WRITE_REVIEW", state.name());
        return requests.get(tenant, service, id, false).request().at(clock.instant());
    }

    @Transactional
    public WriteRequest reconcile(RequestContext actor, String service, String id, Outcome outcome, String note) {
        actor.actor().require(Role.REVIEWER);
        Checks.text(note, 400, "Reconciliation evidence");
        Checks.demand(outcome != null, "A reconciliation outcome is required.");
        String tenant = actor.actor().tenant();
        WriteRequest request = requests.get(tenant, service, id, true).request().at(clock.instant());
        if (request.state() != State.UNKNOWN) {
            throw Problem.conflict("Only an uncertain write request can be reconciled.");
        }
        requests.reconcile(tenant, service, id, actor.actor().subject(), outcome, note);
        audit(actor, service, request, "WRITE_RECONCILE", outcome.name());
        return requests.get(tenant, service, id, false).request();
    }

    private static boolean payloadsAvailable(WriteRequest request) {
        return request.state() == State.PENDING || request.state() == State.APPROVED
                || request.state() == State.EXECUTING || request.state() == State.UNKNOWN;
    }

    private static boolean sameConnectionEpoch(WriteRequest request, BusinessConnections.State state) {
        return state.enabled() && request.connectionEpoch() == state.epoch();
    }

    private void requireEmployeeOwner(View view, WriteRequest request) {
        if (request.employeePrincipal() != null && (view.request().workload() == null
                || !request.employeePrincipal().equals(json.hash(view.request().workload())))) {
            throw Problem.unavailable();
        }
    }

    private void audit(RequestContext actor, String service, WriteRequest request, String action, String result) {
        store.audit(actor, service, request.releaseId(), action, request.id(), result, 0);
    }

    private static void requireCurrent(ServicePointer requested, ServicePointer current) {
        if (current.suspended() || !requested.equals(current)) {
            throw stale();
        }
    }

    private static void requireCurrent(WriteRequest request, ServicePointer pointer) {
        if (!matches(request, pointer)) {
            throw stale();
        }
    }

    private static boolean matches(WriteRequest request, ServicePointer pointer) {
        return !pointer.suspended() && Objects.equals(pointer.releaseId(), request.releaseId())
                && pointer.activationEpoch() == request.activationEpoch() && pointer.policyEpoch() == request.policyEpoch();
    }

    private static Problem stale() {
        return new Problem(409, "WRITE_REQUEST_STALE", "The service release, authorization, connection or employee delegation changed.");
    }
}
