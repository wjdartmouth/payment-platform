package com.wjdartmouth.paymentplatform.outbox;

import java.util.UUID;

public record OutboxMessage(UUID id, UUID aggregateId, String eventType, String payload, int attemptCount) {
}
