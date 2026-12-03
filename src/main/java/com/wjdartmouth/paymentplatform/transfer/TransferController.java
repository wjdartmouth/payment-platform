package com.wjdartmouth.paymentplatform.transfer;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/transfers")
public class TransferController {
    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    @PostMapping
    public ResponseEntity<TransferResponse> createTransfer(
            @Valid @RequestBody TransferRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        TransferResult result = transferService.createTransfer(request, idempotencyKey);
        ResponseEntity.BodyBuilder response = ResponseEntity
                .status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .location(URI.create("/v1/transfers/" + result.transfer().transferId()));
        if (result.replayed()) {
            response.header("Idempotency-Replayed", "true");
        }
        return response.body(result.transfer());
    }

    @GetMapping("/{transferId}")
    public TransferResponse getTransfer(@PathVariable UUID transferId) {
        return transferService.getTransfer(transferId);
    }
}
