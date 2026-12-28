package com.ta3afi.payments

import com.sun.net.httpserver.HttpServer
import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.error.ApiException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Duration
import java.util.UUID

/** The real client against a local stub. It proves what we send and read, not that Paymob agrees. */
class PaymobGatewayTest {
    private var server: HttpServer? = null
    private var authorization: String? = null
    private var sent = ""

    @AfterEach fun stop() { server?.stop(0) }

    private fun gateway(status: Int, response: String, delayMs: Long = 0): PaymobGateway {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/v1/intention/") { x ->
            authorization = x.requestHeaders.getFirst("Authorization")
            sent = x.requestBody.readBytes().decodeToString()
            Thread.sleep(delayMs)
            x.responseHeaders.add("Content-Type", "application/json")
            x.sendResponseHeaders(status, response.toByteArray().size.toLong())
            x.responseBody.use { it.write(response.toByteArray()) }
        }
        s.start()
        server = s
        return PaymobGateway(AppProperties.Paymob("sk", "pk", "hm", listOf(11), "http://127.0.0.1:${s.address.port}", readTimeoutMs = 500))
    }

    private val command = OrderCommand(UUID.randomUUID(), BigDecimal("12.50"), "EGP", "QR", "Sara", "", "s@example.com", null)

    @Test
    fun `sends cents, the secret key and our reference, and builds the checkout link`() {
        val order = gateway(201, """{"intention_order_id":99,"client_secret":"cs"}""").createOrder(command)
        assertEquals("99", order.orderId)
        assertTrue(order.checkoutUrl.endsWith("/unifiedcheckout/?publicKey=pk&clientSecret=cs"), order.checkoutUrl)
        assertEquals("Token sk", authorization)
        assertTrue(sent.contains("\"amount\":1250") && sent.contains(command.paymentId.toString()), sent)
    }

    @Test
    fun `an error answer is reported as unavailable`() {
        val gateway = gateway(500, "{}")
        assertEquals("payment-gateway-unavailable", assertThrows(ApiException::class.java) { gateway.createOrder(command) }.code)
    }

    @Test
    fun `a gateway that hangs is given up on`() {
        val gateway = gateway(201, """{"intention_order_id":1,"client_secret":"c"}""", delayMs = 4000)
        assertTimeoutPreemptively(Duration.ofSeconds(3)) { assertThrows(ApiException::class.java) { gateway.createOrder(command) } }
    }
}
