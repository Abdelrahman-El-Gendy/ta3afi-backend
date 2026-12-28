package com.ta3afi.payments

import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.ApiException
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class GatewayOrder(val orderId: String, val checkoutUrl: String)

data class OrderCommand(val paymentId: UUID, val amount: BigDecimal, val currency: String, val channel: String, val firstName: String, val lastName: String, val email: String, val phone: String?)

/** Provider-neutral: only creates an order. A payment's status is never taken from this call, only from the webhook. */
interface PaymentGateway {
    val name: String
    fun createOrder(command: OrderCommand): GatewayOrder
}

/** Paymob Intention API plus Unified Checkout. Card data is entered on Paymob's page and never reaches this server. */
class PaymobGateway(private val props: AppProperties.Paymob) : PaymentGateway {
    override val name = "PAYMOB"
    private val log = LoggerFactory.getLogger(javaClass)

    private val client = RestClient.builder().baseUrl(props.baseUrl).requestFactory(
        SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(Duration.ofMillis(props.connectTimeoutMs.toLong()))
            setReadTimeout(Duration.ofMillis(props.readTimeoutMs.toLong()))
        },
    ).build()

    override fun createOrder(command: OrderCommand): GatewayOrder {
        if (props.secretKey.isBlank() || props.publicKey.isBlank() || props.integrationIds.isEmpty()) unavailable()
        val cents = command.amount.movePointRight(2).longValueExact()
        val body = mapOf(
            "amount" to cents,
            "currency" to command.currency,
            "payment_methods" to props.integrationIds,
            "items" to listOf(mapOf("name" to "Session", "amount" to cents)),
            "billing_data" to mapOf(
                "first_name" to command.firstName, "last_name" to command.lastName.ifBlank { command.firstName },
                "email" to command.email, "phone_number" to (command.phone ?: "NA"),
            ),
            "special_reference" to command.paymentId.toString(),
        )
        val response = try {
            client.post().uri(props.intentionPath)
                .header("Authorization", "Token ${props.secretKey}").header("Content-Type", "application/json")
                .body(body).retrieve().body(JsonNode::class.java)
        } catch (e: Exception) {
            log.warn("Paymob intention failed: {}", e.javaClass.simpleName)
            unavailable()
        }
        val orderId = response?.get("intention_order_id")?.asString()
        val secret = response?.get("client_secret")?.asString()
        if (orderId == null || secret == null) unavailable()
        return GatewayOrder(orderId, "${props.baseUrl}${props.checkoutPath}?publicKey=${props.publicKey}&clientSecret=$secret")
    }

    private fun unavailable(): Nothing = throw ApiException(HttpStatus.SERVICE_UNAVAILABLE, "payment-gateway-unavailable")
}

/** The signed facts of one "transaction processed" callback. Everything else in the body is ignored. */
data class GatewayTransaction(
    val transactionId: String, val orderId: String, val amountCents: Long, val currency: String,
    val success: Boolean, val pending: Boolean, val child: Boolean, val refunded: Boolean, val voided: Boolean,
    val auth: Boolean, val capture: Boolean,
)

/**
 * HMAC-SHA512 over Paymob's fixed field order, hex encoded, sent as `?hmac=`. The values are joined without
 * separators, so the signature alone does not fix where one ends: each field we rely on must also have its own shape.
 */
@Component
class PaymobSignature(private val props: AppProperties) {
    private val fields = listOf(
        "amount_cents", "created_at", "currency", "error_occured", "has_parent_transaction", "id", "integration_id", "is_3d_secure",
        "is_auth", "is_capture", "is_refunded", "is_standalone_payment", "is_voided", "order.id", "owner", "pending",
        "source_data.pan", "source_data.sub_type", "source_data.type", "success",
    )

    private val digits = Regex("[0-9]+")
    private val flag = Regex("true|false")
    private val shapes = mapOf(
        "amount_cents" to digits, "id" to digits, "order.id" to digits, "owner" to digits,
        "created_at" to Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?(Z|[+-]\d{2}:\d{2})?"""),
        "currency" to Regex("[A-Z]{3}"),
        // Ends the transaction id: only a configured id may follow it.
        "integration_id" to Regex(props.paymob.integrationIds.joinToString("|").ifEmpty { "(?!)" }),
    ) + listOf(
        "error_occured", "has_parent_transaction", "is_3d_secure", "is_auth", "is_capture", "is_refunded", "is_standalone_payment",
        "is_voided", "pending", "success",
    ).associateWith { flag }

    /** The signed transaction, or null when the signature is missing or wrong, a field is malformed, or nothing is configured. */
    fun verify(body: JsonNode, hmac: String?): GatewayTransaction? {
        val secret = props.paymob.hmacSecret
        val obj = body.get("obj") ?: return null
        if (secret.isBlank() || hmac.isNullOrBlank()) return null
        val values = fields.map { path -> path.split('.').fold<String, JsonNode?>(obj) { node, key -> node?.get(key) } ?: return null }
        if (values.any { !it.isValueNode }) return null
        val texts = values.map { if (it.isNull) "" else it.asString() }
        if (fields.indices.any { i -> shapes[fields[i]]?.matches(texts[i]) == false }) return null
        val text = texts.joinToString("")
        val mac = Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA512")) }
        val expected = mac.doFinal(text.toByteArray()).joinToString("") { "%02x".format(it) }
        if (!MessageDigest.isEqual(expected.toByteArray(), hmac.lowercase().toByteArray())) return null
        fun value(name: String) = texts[fields.indexOf(name)]
        fun flag(name: String) = value(name) == "true"
        return GatewayTransaction(
            value("id"), value("order.id"), value("amount_cents").toLongOrNull() ?: return null, value("currency"),
            flag("success"), flag("pending"), flag("has_parent_transaction"), flag("is_refunded"), flag("is_voided"),
            flag("is_auth"), flag("is_capture"),
        )
    }
}

@Configuration
class PaymobConfig {
    @Bean
    fun paymentGateway(props: AppProperties): PaymentGateway = PaymobGateway(props.paymob)
}
