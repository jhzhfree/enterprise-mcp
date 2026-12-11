package io.enterprisemcp.admin;

import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.WriteLedger;
import io.enterprisemcp.runtime.WriteLedger.Queue;
import io.enterprisemcp.runtime.WriteRequest.Outcome;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/v1")
class WriteController {
    private static final String REQUESTS = "/services/{slug}/write-requests";
    private final WriteLedger ledger;

    WriteController(WriteLedger ledger) {
        this.ledger = ledger;
    }

    record Decision(String payloadHash, Boolean approve, String note) {}
    record Reconciliation(Outcome outcome, String evidence) {}

    @GetMapping("/write-requests/{id}/reference")
    AdminController.Envelope locate(HttpServletRequest request, @PathVariable String id) {
        requireId(id);
        return AdminController.answer(request, ledger.locate(AdminController.context(request), id));
    }

    @GetMapping("/write-queue")
    AdminController.Envelope queue(HttpServletRequest request, @RequestParam Queue queue,
                                   @RequestParam(required = false) String service,
                                   @RequestParam(required = false) String approvalId,
                                   @RequestParam(defaultValue = "false") boolean requestedOnly,
                                   @RequestParam(defaultValue = "9223372036854775807") long before,
                                   @RequestParam(defaultValue = "50") int limit) {
        return AdminController.answer(request, ledger.queue(AdminController.context(request), queue, service,
                approvalId, requestedOnly, before, limit));
    }

    @GetMapping(REQUESTS)
    AdminController.Envelope list(HttpServletRequest request, @PathVariable String slug,
                                  @RequestParam(defaultValue = "9223372036854775807") long before,
                                  @RequestParam(defaultValue = "50") int limit) {
        return AdminController.answer(request, ledger.list(AdminController.context(request), slug, before, limit));
    }

    @GetMapping(REQUESTS + "/{id}")
    AdminController.Envelope detail(HttpServletRequest request, @PathVariable String slug, @PathVariable String id) {
        requireId(id);
        return AdminController.answer(request, ledger.detail(AdminController.context(request), slug, id));
    }

    @PostMapping(REQUESTS + "/{id}/decision")
    AdminController.Envelope decide(HttpServletRequest request, @PathVariable String slug, @PathVariable String id,
                                   @RequestBody Decision form) {
        requireId(id);
        Checks.demand(form.approve() != null, "A review decision is required.");
        return AdminController.answer(request, ledger.decide(AdminController.context(request), slug, id, form.payloadHash(),
                form.approve(), form.note()));
    }

    @PostMapping(REQUESTS + "/{id}/reconciliation")
    AdminController.Envelope reconcile(HttpServletRequest request, @PathVariable String slug, @PathVariable String id,
                                      @RequestBody Reconciliation form) {
        requireId(id);
        return AdminController.answer(request, ledger.reconcile(AdminController.context(request), slug, id, form.outcome(), form.evidence()));
    }

    private static void requireId(String id) {
        if (!Checks.uuid(id)) {
            throw Problem.missing();
        }
    }
}
