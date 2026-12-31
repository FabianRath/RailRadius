package com.railradius.controller;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

// A real server, as the forward of /graph and /landscape to the page and Tomcat's compression would not show with MockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class GraphEndpointTest {

    @LocalServerPort
    int port;

    @Test
    void withoutTimetablesTheGraphIsEmptyListsThatABrowserNeedNotLoadTwice() throws Exception {
        HttpResponse<String> first = get("/api/graph");
        String etag = first.headers().firstValue("ETag").orElseThrow();
        HttpResponse<String> again = get("/api/graph", "If-None-Match", etag);

        assertThat(first.body()).isEqualTo("{\"stations\":[],\"links\":[]}");
        assertThat(first.headers().firstValue("Cache-Control")).hasValue("no-cache");
        assertThat(again.statusCode()).isEqualTo(304);
    }

    @Test
    void withoutALayoutFileThereAreNoPositions() throws Exception {
        assertThat(get("/api/graph/layout").statusCode()).isEqualTo(404);
        assertThat(send(head("/api/graph/layout")).statusCode()).isEqualTo(404);
    }

    @Test
    void theGraphPageIsThePageOfTheSearchWithTheSameHeadersAndCaching() throws Exception {
        assertIsTheSearchsPage("/graph");
    }

    @Test
    void theLandscapePageIsThatPageToo() throws Exception {
        assertIsTheSearchsPage("/landscape");
        assertThat(get("/landscape/").statusCode()).isEqualTo(404);
    }

    private void assertIsTheSearchsPage(String path) throws IOException, InterruptedException {
        HttpResponse<String> search = get("/");
        HttpResponse<String> graph = get(path);

        assertThat(graph.statusCode()).isEqualTo(200);
        assertThat(graph.body()).isEqualTo(search.body()).contains("<title>RailRadius</title>");
        for (String header : new String[] {"Content-Type", "Cache-Control", "Last-Modified", "Content-Security-Policy",
                "Cross-Origin-Opener-Policy", "Cross-Origin-Embedder-Policy", "X-Frame-Options"}) {
            assertThat(graph.headers().firstValue(header)).as(header).isPresent()
                    .isEqualTo(search.headers().firstValue(header));
        }
    }

    @Test
    void aBrowserThatHasTheGraphPageGetsNotModified() throws Exception {
        String modified = get("/graph").headers().firstValue("Last-Modified").orElseThrow();

        assertThat(get("/graph?from=alpha:A1", "If-Modified-Since", modified).statusCode()).isEqualTo(304);
    }

    @Test
    void theGraphPageCanBeAskedForItsHeadersAlone() throws Exception {
        assertThat(send(head("/graph")).statusCode()).isEqualTo(200);
    }

    @Test
    void theGraphPageIsCompressedAsTheSearchsIs() throws Exception {
        assertThat(get("/graph", "Accept-Encoding", "gzip").headers().firstValue("Content-Encoding"))
                .hasValue("gzip");
    }

    // The page's relative addresses would lead nowhere from below /graph
    @Test
    void addressesBelowTheGraphPageAreNotFound() throws Exception {
        assertThat(get("/graph/").statusCode()).isEqualTo(404);
        assertThat(get("/graph/x").statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> get(String path, String... headers) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path));
        if (headers.length > 0) request.headers(headers);
        return send(request.build());
    }

    private HttpRequest head(String path) {
        return HttpRequest.newBuilder(uri(path)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
