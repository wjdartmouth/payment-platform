package com.wjdartmouth.paymentplatform.operations;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/operations")
public class OperationsController {
    private final ReconciliationService reconciliationService;

    public OperationsController(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @GetMapping("/reconciliation")
    public ReconciliationResponse reconcile() {
        return reconciliationService.reconcile();
    }
}
