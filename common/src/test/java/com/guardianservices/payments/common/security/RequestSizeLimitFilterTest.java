package com.guardianservices.payments.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestSizeLimitFilterTest {

    private static final int LIMIT = 1024;
    private final RequestSizeLimitFilter filter = new RequestSizeLimitFilter(LIMIT, new ObjectMapper());

    private static MockHttpServletRequest post(byte[] body) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/v1/transfers");
        r.setContent(body);
        return r;
    }

    @Test
    void aBodyWithinTheLimitPassesThrough() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean reached = new AtomicBoolean();
        filter.doFilter(post(new byte[LIMIT]), res, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse resp) {
                reached.set(true);
            }
        });
        assertThat(reached).isTrue();
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    void aDeclaredLengthOverTheLimitIsRefusedWith413BeforeAnythingReadsIt() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean reached = new AtomicBoolean();
        filter.doFilter(post(new byte[LIMIT + 1]), res, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse resp) {
                reached.set(true);
            }
        });
        assertThat(reached).isFalse();
        assertThat(res.getStatus()).isEqualTo(413);
        assertThat(res.getContentType()).startsWith("application/problem+json");
        assertThat(res.getContentAsString()).contains("PAYLOAD_TOO_LARGE");
    }

    @Test
    void aBodyOfUnknownLengthIsCountedAsItIsRead() throws Exception {
        // declared length unknown, as with Transfer-Encoding: chunked
        MockHttpServletRequest unknown = new MockHttpServletRequest("POST", "/x") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        unknown.setContent(new byte[LIMIT + 10]);
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(unknown, res, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse resp) {
                assertThatThrownBy(() -> ((HttpServletRequest) req).getInputStream().readAllBytes())
                        .isInstanceOf(BodyTooLargeException.class);
            }
        });
    }
}
