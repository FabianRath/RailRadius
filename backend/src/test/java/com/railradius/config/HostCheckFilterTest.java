package com.railradius.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class HostCheckFilterTest {

    private final HostCheckFilter filter = new HostCheckFilter(" RailRadius.example.org , other.example.org");

    @Test
    void loopbackNamesAndTheConfiguredHostsPassAnyPortAnyCase() throws Exception {
        for (String host : new String[] {"localhost", "127.0.0.1", "[::1]", "railradius.example.org",
                "OTHER.example.org"}) {
            assertThat(handled(host)).as(host).isTrue();
        }
    }

    // GHSA-rfx9-3m5v-q8pp: a rebound page keeps its own name as Host
    @Test
    void anyOtherHostGets421AndNeverReachesTheApp() throws Exception {
        MockHttpServletRequest request = requestTo("attacker.example");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean handled = new AtomicBoolean();

        filter.doFilter(request, response, (req, res) -> handled.set(true));

        assertThat(response.getStatus()).isEqualTo(HostCheckFilter.MISDIRECTED_REQUEST);
        assertThat(handled).isFalse();
    }

    @Test
    void withoutConfiguredHostsOnlyLoopbackNamesPass() throws Exception {
        HostCheckFilter loopbackOnly = new HostCheckFilter("");
        MockHttpServletResponse response = new MockHttpServletResponse();

        loopbackOnly.doFilter(requestTo("railradius.example.org"), response, (req, res) -> {});

        assertThat(response.getStatus()).isEqualTo(HostCheckFilter.MISDIRECTED_REQUEST);
    }

    private boolean handled(String host) throws Exception {
        AtomicBoolean handled = new AtomicBoolean();
        filter.doFilter(requestTo(host), new MockHttpServletResponse(), (req, res) -> handled.set(true));
        return handled.get();
    }

    private static MockHttpServletRequest requestTo(String host) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/health");
        request.setServerName(host);
        return request;
    }
}
