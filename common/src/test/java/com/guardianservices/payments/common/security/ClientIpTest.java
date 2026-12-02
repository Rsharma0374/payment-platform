package com.guardianservices.payments.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientIpTest {

    private static MockHttpServletRequest from(String peer) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(peer);
        return r;
    }

    @Test
    void usesThePeerAddressWhenNoProxyIsTrusted() {
        MockHttpServletRequest r = from("203.0.113.9");
        r.addHeader("X-Real-IP", "198.51.100.1");
        r.addHeader("X-Forwarded-For", "198.51.100.2");
        assertThat(ClientIp.resolve(r, List.of())).isEqualTo("203.0.113.9");
    }

    @Test
    void believesXRealIpOnlyFromATrustedProxy() {
        MockHttpServletRequest viaKong = from("10.0.0.5");
        viaKong.addHeader("X-Real-IP", "198.51.100.1");
        assertThat(ClientIp.resolve(viaKong, List.of("10.0.0.5"))).isEqualTo("198.51.100.1");

        MockHttpServletRequest spoofed = from("203.0.113.9");   // not Kong: the header is just a claim
        spoofed.addHeader("X-Real-IP", "198.51.100.1");
        assertThat(ClientIp.resolve(spoofed, List.of("10.0.0.5"))).isEqualTo("203.0.113.9");
    }

    @Test
    void xForwardedForIsNeverUsedEvenFromATrustedProxy() {
        MockHttpServletRequest r = from("10.0.0.5");
        r.addHeader("X-Forwarded-For", "198.51.100.77, 10.0.0.5");
        assertThat(ClientIp.resolve(r, List.of("10.0.0.5"))).isEqualTo("10.0.0.5");
    }

    @Test
    void aTrustedProxyHeaderThatIsNotAnIpLiteralIsIgnored() {
        for (String bad : new String[] {"1.2.3.4\nforged log line", "<script>", "a b", "x".repeat(60), ""}) {
            MockHttpServletRequest r = from("10.0.0.5");
            r.addHeader("X-Real-IP", bad);
            assertThat(ClientIp.resolve(r, List.of("10.0.0.5"))).as(bad).isEqualTo("10.0.0.5");
        }
    }
}
