package com.ta3afi.sessions

import com.ta3afi.common.config.AppProperties
import com.ta3afi.common.crypto.FieldCipher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import javax.crypto.AEADBadTagException

class AdherenceCalculatorTest {
    private val start = LocalDate.of(2026, 1, 1)

    private fun step(expected: Int, completed: Int) = StepProgress(UUID.randomUUID(), "s", expected, completed, false)

    @Test
    fun `a weekly frequency expects its share of each started week`() {
        assertEquals(1, AdherenceCalculator.expected(3, null, start, null, start)) // day 1: ceil(3/7)
        assertEquals(3, AdherenceCalculator.expected(3, null, start, null, start.plusDays(6))) // one week
        assertEquals(6, AdherenceCalculator.expected(3, null, start, null, start.plusDays(13))) // two weeks
        assertEquals(0, AdherenceCalculator.expected(3, null, start, null, start.minusDays(1))) // not started
    }

    @Test
    fun `the expectation stops growing after the plan's end date`() {
        val end = start.plusDays(6)
        assertEquals(3, AdherenceCalculator.expected(3, null, start, end, start.plusDays(60)))
    }

    @Test
    fun `a dated step expects one completion once it is due, an unscheduled step nothing`() {
        assertEquals(0, AdherenceCalculator.expected(null, start.plusDays(3), start, null, start.plusDays(2)))
        assertEquals(1, AdherenceCalculator.expected(null, start.plusDays(3), start, null, start.plusDays(3)))
        assertEquals(0, AdherenceCalculator.expected(null, null, start, null, start.plusDays(30)))
    }

    @Test
    fun `percent is completed over expected, capped per step, and null with nothing expected`() {
        assertNull(AdherenceCalculator.percent(listOf(step(0, 0), step(0, 5))))
        assertEquals(50, AdherenceCalculator.percent(listOf(step(4, 2))))
        assertEquals(100, AdherenceCalculator.percent(listOf(step(2, 9))), "extra work on one step does not exceed 100")
        assertEquals(50, AdherenceCalculator.percent(listOf(step(2, 9), step(2, 0))), "extra work on one step does not hide a missed step")
        assertEquals(33, AdherenceCalculator.percent(listOf(step(3, 1))))
    }
}

class FieldCipherTest {
    private fun cipher(key: ByteArray = ByteArray(32) { it.toByte() }) =
        FieldCipher(AppProperties(jwt = AppProperties.Jwt(secret = "x"), hashKey = "h", encryptionKey = Base64.getEncoder().encodeToString(key)))

    @Test
    fun `round trip, with a fresh IV and no plain text in the stored bytes`() {
        val c = cipher()
        val a = c.encrypt("penicillin allergy", "row:1")!!
        val b = c.encrypt("penicillin allergy", "row:1")!!
        assertEquals("penicillin allergy", c.decrypt(a, "row:1"))
        assertFalse(a.contentEquals(b), "the IV is random per value")
        assertFalse(String(a, Charsets.ISO_8859_1).contains("penicillin"))
    }

    @Test
    fun `a value moved to another row or a tampered value does not decrypt`() {
        val c = cipher()
        val stored = c.encrypt("secret", "row:1")!!
        assertThrows(AEADBadTagException::class.java) { c.decrypt(stored, "row:2") }
        stored[stored.size - 1] = (stored[stored.size - 1].toInt() xor 1).toByte()
        assertThrows(AEADBadTagException::class.java) { c.decrypt(stored, "row:1") }
    }

    @Test
    fun `null stays null and a wrong key cannot read it`() {
        assertNull(cipher().encrypt(null, "x"))
        assertNull(cipher().decrypt(null, "x"))
        val stored = cipher().encrypt("secret", "row")!!
        assertThrows(AEADBadTagException::class.java) { cipher(ByteArray(32) { 7 }).decrypt(stored, "row") }
        assertNotEquals(0, stored.size)
    }

    @Test
    fun `the key must be 32 bytes of base64`() {
        assertThrows(IllegalArgumentException::class.java) { cipher(ByteArray(16)) }
        assertThrows(IllegalArgumentException::class.java) {
            FieldCipher(AppProperties(jwt = AppProperties.Jwt(secret = "x"), hashKey = "h", encryptionKey = "change-me-run-openssl-rand-base64-32"))
        }
    }
}
