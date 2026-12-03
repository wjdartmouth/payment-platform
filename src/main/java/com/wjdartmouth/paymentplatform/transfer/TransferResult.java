package com.wjdartmouth.paymentplatform.transfer;

public record TransferResult(TransferResponse transfer, boolean replayed) {
}
