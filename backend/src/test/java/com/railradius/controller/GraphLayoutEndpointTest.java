package com.railradius.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

// With a layout file; GraphEndpointTest has the answer without one
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class GraphLayoutEndpointTest {

    @TempDir
    static Path tempDir;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void layoutFile(DynamicPropertyRegistry registry) throws IOException {
        Path file = tempDir.resolve("graph-layout.tsv.gz");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
            out.write("alpha:A1\t1\t2\n".getBytes(StandardCharsets.UTF_8));
        }
        registry.add("railradius.graph.layout-file", file::toString);
    }

    @Test
    void thePositionsNameTheGraphAndAreSentAsItIs() throws Exception {
        String graphVersion = send("GET", "/api/graph").headers().firstValue("ETag").orElseThrow().replace("\"", "");

        HttpResponse<byte[]> layout = send("GET", "/api/graph/layout");
        String etag = layout.headers().firstValue("ETag").orElseThrow();

        assertThat(new String(layout.body(), StandardCharsets.UTF_8))
                .isEqualTo("{\"graph\":\"" + graphVersion + "\",\"positions\":[]}");
        assertThat(layout.headers().firstValue("Cache-Control")).hasValue("no-cache");
        assertThat(send("GET", "/api/graph/layout", "If-None-Match", etag).statusCode()).isEqualTo(304);
    }

    @Test
    void thePositionsAreGzippedWhereTheClientTakesIt() throws Exception {
        HttpResponse<byte[]> layout = send("GET", "/api/graph/layout", "Accept-Encoding", "gzip");

        assertThat(layout.headers().firstValue("Content-Encoding")).hasValue("gzip");
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(layout.body()))) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).startsWith("{\"graph\":");
        }
    }

    // The page asks for the headers alone to decide whether it offers the whole network
    @Test
    void thePositionsCanBeAskedForTheirHeadersAlone() throws Exception {
        HttpResponse<byte[]> head = send("HEAD", "/api/graph/layout");

        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.headers().firstValue("ETag")).isPresent();
        assertThat(head.body()).isEmpty();
    }

    private HttpResponse<byte[]> send(String method, String path, String... headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) request.headers(headers);
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        }
    }
}
