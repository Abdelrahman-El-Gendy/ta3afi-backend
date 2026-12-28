package com.ta3afi.payments

import com.ta3afi.common.error.ApiException
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.data.domain.Pageable
import org.springframework.data.web.PageableDefault
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.util.UUID

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Payments")
class PaymentController(private val service: PaymentService) {

    @PutMapping("/appointments/{id}/price")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Set the price of a session")
    fun price(@PathVariable id: UUID, @Valid @RequestBody body: PriceRequest) = service.setPrice(id, body.price!!)

    @PostMapping("/appointments/{id}/payments/cash")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('MANAGER','ASSISTANT')")
    @Operation(summary = "Record cash received. An assistant only for the linked doctor. Send Idempotency-Key so a retry records once.")
    fun cash(@PathVariable id: UUID, @Valid @RequestBody body: CashPaymentRequest, @RequestHeader("Idempotency-Key", required = false) key: UUID?) =
        service.cash(id, body, key)

    @PostMapping("/appointments/{id}/payments/online")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PATIENT')")
    @Operation(summary = "Start an online payment and get the checkout URL. It stays PENDING until the gateway's verified webhook.")
    fun online(@PathVariable id: UUID, @Valid @RequestBody body: OnlinePaymentRequest, @RequestHeader("Idempotency-Key", required = false) key: UUID?) =
        service.online(id, body, key)

    @GetMapping("/payments")
    @PreAuthorize("hasAnyRole('MANAGER','PATIENT')")
    @Operation(summary = "Payment and invoice history: the patient's own, or the branch's for a manager")
    fun list(@PageableDefault(size = 20) pageable: Pageable) = service.list(pageable)

    @GetMapping("/payments/refunds-due")
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Payments with money still owed back, from a cancellation or paid above the price; refundable is the amount")
    fun refundsDue(@PageableDefault(size = 20) pageable: Pageable) = service.refundsDue(pageable)

    @GetMapping("/payments/{id}")
    @PreAuthorize("hasAnyRole('MANAGER','ASSISTANT','PATIENT')")
    @Operation(summary = "One receipt")
    fun get(@PathVariable id: UUID) = service.get(id)

    @PostMapping("/payments/{id}/refund")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('MANAGER')")
    @Operation(summary = "Record a cash refund paid out, when the refund policy allows it")
    fun refund(@PathVariable id: UUID) = service.refund(id)
}

/** Called by the gateway, so there is no access token: the HMAC signature is the authentication. */
@RestController
@Tag(name = "Payments")
class PaymobWebhookController(private val signature: PaymobSignature, private val service: WebhookService) {

    @PostMapping("/api/v1/payments/webhooks/paymob")
    @Operation(summary = "Paymob transaction callback (HMAC-verified)")
    fun paymob(@RequestBody body: JsonNode, @RequestParam(required = false) hmac: String?): ResponseEntity<Void> {
        val transaction = signature.verify(body, hmac) ?: throw ApiException(HttpStatus.UNAUTHORIZED, "unauthorized")
        // Not a 2xx, so the gateway may deliver it again once the order is known.
        if (service.apply(transaction) == UNKNOWN_ORDER) throw ApiException(HttpStatus.CONFLICT, UNKNOWN_ORDER)
        return ResponseEntity.ok().build()
    }
}
