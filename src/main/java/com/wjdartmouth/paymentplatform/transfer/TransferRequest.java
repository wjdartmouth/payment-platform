package com.wjdartmouth.paymentplatform.transfer;

import java.util.UUID;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

public record TransferRequest(
        @NotNull UUID sourceAccountId,
        @NotNull UUID destinationAccountId,
        @Positive long amountMinor,
        @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {
}
