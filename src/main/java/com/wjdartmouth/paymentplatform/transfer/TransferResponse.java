package com.wjdartmouth.paymentplatform.transfer;

import java.time.OffsetDateTime;
import java.util.UUID;

public record TransferResponse(
        UUID transferId,
        String status,
        UUID sourceAccountId,
        UUID destinationAccountId,
        long amountMinor,
        String currency,
        OffsetDateTime createdAt) {
}
