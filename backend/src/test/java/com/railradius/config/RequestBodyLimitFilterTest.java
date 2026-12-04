package com.railradius.config;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestBodyLimitFilterTest {

    private final RequestBodyLimitFilter filter = new RequestBodyLimitFilter();

    @Test
    void smallBodyReachesTheHandlerUnchanged() throws Exception {
        byte[] body = "{\"version\":\"v\",\"rides\":[]}".getBytes();
        AtomicReference<byte[]> read = new AtomicReference<>();

        MockHttpServletResponse response = run(post(body, true), (req, res) -> {
            try (InputStream in = req.getInputStream()) {
                read.set(in.readAllBytes());
            }
        });

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(read.get()).isEqualTo(body);
    }

    @Test
    void declaredOversizedBodyIsRefusedWith413BeforeTheHandlerRuns() throws Exception {
        AtomicBoolean handled = new AtomicBoolean();

        MockHttpServletResponse response = run(post(new byte[RequestBodyLimitFilter.MAX_BODY_BYTES + 1], true),
                (req, res) -> handled.set(true));

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(handled).isFalse();
    }

    @Test
    void undeclaredOversizedBodyFailsOnceTheLimitIsRead() {
        MockHttpServletRequest request = post(new byte[RequestBodyLimitFilter.MAX_BODY_BYTES * 4], false);

        assertThatThrownBy(() -> run(request, (req, res) -> {
            try (InputStream in = req.getInputStream()) {
                in.readAllBytes();
            }
        })).isInstanceOf(IOException.class);
    }

    @Test
    void bodyOfExactlyTheLimitIsAllowed() throws Exception {
        AtomicReference<Integer> length = new AtomicReference<>();

        MockHttpServletResponse response = run(post(new byte[RequestBodyLimitFilter.MAX_BODY_BYTES], false),
                (req, res) -> length.set(req.getInputStream().readAllBytes().length));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(length.get()).isEqualTo(RequestBodyLimitFilter.MAX_BODY_BYTES);
    }

    private static MockHttpServletRequest post(byte[] body, boolean declareLength) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/reachability/ride-journey") {
            @Override
            public long getContentLengthLong() {
                return declareLength ? super.getContentLengthLong() : -1;
            }

            @Override
            public int getContentLength() {
                return declareLength ? super.getContentLength() : -1;
            }
        };
        request.setContentType("application/json");
        request.setContent(body);
        return request;
    }

    private MockHttpServletResponse run(MockHttpServletRequest request, FilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }
}
