package com.wjdartmouth.paymentplatform.operations;

import java.time.OffsetDateTime;

public record ReconciliationResponse(
        boolean balanced,
        int accountCount,
        int accountBalanceMismatches,
        int transferCount,
        int transferInvariantViolations,
        OffsetDateTime checkedAt) {
}
