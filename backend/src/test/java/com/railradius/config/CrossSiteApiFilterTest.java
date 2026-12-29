package com.railradius.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class CrossSiteApiFilterTest {

    private final CrossSiteApiFilter filter = new CrossSiteApiFilter();

    // GHSA-3vrx-845j-5xjp: another site's image or no-cors fetch would run a search per visitor
    @Test
    void apiRequestSentForAnotherSiteGets403AndNeverReachesTheApp() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean handled = new AtomicBoolean();

        filter.doFilter(request("/api/reachability/journey", "cross-site"), response,
                (req, res) -> handled.set(true));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(handled).isFalse();
    }

    @Test
    void ownPagesRequestsToolsWithoutTheHeaderAndCrossSitePageLoadsPass() throws Exception {
        assertThat(handled(request("/api/health", "same-origin"))).isTrue();
        assertThat(handled(request("/api/health", "none"))).isTrue();
        assertThat(handled(request("/api/health", null))).isTrue();
        assertThat(handled(request("/", "cross-site"))).isTrue();
    }

    private boolean handled(MockHttpServletRequest request) throws Exception {
        AtomicBoolean handled = new AtomicBoolean();
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> handled.set(true));
        return handled.get();
    }

    private static MockHttpServletRequest request(String path, String secFetchSite) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setServletPath(path);
        if (secFetchSite != null) request.addHeader("Sec-Fetch-Site", secFetchSite);
        return request;
    }
}
