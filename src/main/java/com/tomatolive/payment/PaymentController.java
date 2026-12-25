package com.tomatolive.payment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M6 — payment provider webhook endpoint.
 * Accepts raw bytes so the HMAC is verified over exactly what was sent, before any JSON parsing.
 */
@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "HMAC-signed payment webhook")
public class PaymentController {

    private final PaymentWebhookService webhookService;

    public PaymentController(PaymentWebhookService webhookService) {
        this.webhookService = webhookService;
    }

    @PostMapping(value = "/webhook", consumes = MediaType.ALL_VALUE)
    @SecurityRequirements
    @Operation(summary = "Receive a signed payment webhook",
            description = "X-Signature: t=<unix>,v1=<hex> where v1 = HMAC-SHA256(secret, t + \".\" + raw_body). "
                    + "The timestamp must be within ±300 seconds. Replays of the same event_id are deduplicated. "
                    + "Only payment.succeeded marks an order paid and unblocks PLACED → ACCEPTED.")
    public WebhookResponse webhook(
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody(required = false) byte[] rawBody) {
        return webhookService.handle(signature, rawBody);
    }
}
