package com.ta3afi.common

import com.ta3afi.common.web.ClientIp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

class ClientIpTest {
    @AfterEach fun clear() = RequestContextHolder.resetRequestAttributes()

    private fun with(addr: String): String? {
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest().apply { remoteAddr = addr }))
        return ClientIp.currentOrNull()
    }

    @Test fun `valid literals are accepted`() {
        assertEquals("203.0.113.9", with("203.0.113.9"))
        assertEquals("0:0:0:0:0:0:0:1", with("::1"))
        assertEquals("2001:db8:0:0:0:0:0:7", with("2001:db8::7%eth0"))
    }

    @Test fun `anything else is rejected without a DNS lookup`() {
        for (bad in listOf("abc", "1.2.3", "999.1.1.1", "1.2.3.4.5", "::zz", "example.com", "", "1.2.3.4; drop table")) assertNull(with(bad), bad)
        RequestContextHolder.resetRequestAttributes()
        assertNull(ClientIp.currentOrNull())
        assertEquals("unknown", ClientIp.current())
    }
}
