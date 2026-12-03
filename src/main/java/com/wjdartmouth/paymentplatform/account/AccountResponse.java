package com.wjdartmouth.paymentplatform.account;

import java.util.UUID;

public record AccountResponse(UUID accountId, String currency, long balanceMinor) {
}
