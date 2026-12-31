package com.railradius.config;

import com.railradius.service.SearchRateLimiter;
import com.railradius.service.SearchRequestValidator;
import com.railradius.service.StartCounts;
import com.railradius.service.TransitGraph;
import com.railradius.service.UsageCounts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class PageViewFilterTest {

    private static final int BUDGET = 200;

    @TempDir
    Path tempDir;

    private UsageCounts counts;
    private PageViewFilter filter;

    @BeforeEach
    void setUp() {
        TransitGraph graph = new TransitGraph();
        counts = new UsageCounts(graph, new SearchRateLimiter(BUDGET, 1), new SearchRequestValidator(graph),
                new StartCounts(graph, tempDir.resolve("start-counts.json").toString()),
                tempDir.resolve("usage-counts.json").toString());
        filter = new PageViewFilter(counts);
    }

    @Test
    void eachLoadOfAPageCountsOneView() throws Exception {
        load("GET", "/", 200);
        load("GET", "/index.html", 200);
        load("GET", "/landscape", 200);
        load("GET", "/graph", 200);
        // A reload the browser answers from its cache after asking the server
        load("GET", "/", 304);

        assertThat(views()).isEqualTo(5);
    }

    @Test
    void otherFilesApiCallsAndRefusedRequestsCountNothing() throws Exception {
        load("GET", "/js/main.js", 200);
        load("GET", "/legal.html", 200);
        load("GET", "/api/health", 200);
        // No page: a 404
        load("GET", "/graph/", 404);
        load("HEAD", "/", 200);
        // A foreign Host header (HostCheckFilter)
        load("GET", "/", 421);

        assertThat(counts.perDay()).isEmpty();
    }

    private void load(String method, String path, int status) throws Exception {
        filter.doFilter(new MockHttpServletRequest(method, path), new MockHttpServletResponse(),
                (req, res) -> ((MockHttpServletResponse) res).setStatus(status));
    }

    private long views() {
        return counts.perDay().getFirst().pageViews();
    }
}
