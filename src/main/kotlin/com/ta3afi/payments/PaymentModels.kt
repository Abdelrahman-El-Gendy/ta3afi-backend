package com.ta3afi.payments

import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Digits
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

data class PriceRequest(@field:NotNull @field:DecimalMin("0") @field:DecimalMax("1000000") @field:Digits(integer = 10, fraction = 2) val price: BigDecimal?)

data class CashPaymentRequest(
    @field:NotNull @field:DecimalMin("0.01") @field:Digits(integer = 10, fraction = 2) val amount: BigDecimal?,
)

data class OnlinePaymentRequest(
    @field:NotNull @field:DecimalMin("0.01") @field:Digits(integer = 10, fraction = 2) val amount: BigDecimal?,
    @field:NotNull @field:Pattern(regexp = "APPLE_PAY|QR|PAYMENT_PAGE") val channel: String?,
)

/** [checkoutUrl] is what the app opens (or shows as a QR code). The status stays PENDING until the gateway's webhook. */
data class OnlinePaymentResponse(val paymentId: UUID, val status: String, val checkoutUrl: String?)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class PaymentResponse(
    val id: UUID,
    val receiptNo: Long,
    val appointmentId: UUID,
    val kind: String,
    val method: String,
    val channel: String?,
    val amount: BigDecimal,
    val currency: String,
    val status: String,
    val handledBy: UUID?,
    val refundOfPaymentId: UUID?,
    val paidAt: Instant?,
    val createdAt: Instant?,
    /** Only in refunds-due: how much of this payment is still owed back. */
    val refundable: BigDecimal? = null,
)
