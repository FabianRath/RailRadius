package com.railradius;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

// A real server: the parsers under test read the connector's own stream, past RequestBodyLimitFilter
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "railradius.admin.token=test-token")
@ActiveProfiles("test")
class RequestBodyParsingTest {

    // Over Spring's default of 1 MB per multipart file, so a parsed body would answer 413
    private static final int FILE_BYTES = 1536 * 1024;

    @LocalServerPort
    int port;

    @Test
    void aChunkedMultipartBodyIsNotParsed() throws IOException, InterruptedException {
        byte[] body = ("--b\r\nContent-Disposition: form-data; name=\"f\"; filename=\"f\"\r\n\r\n"
                + "a".repeat(FILE_BYTES) + "\r\n--b--\r\n").getBytes(StandardCharsets.US_ASCII);
        HttpRequest request = request("/api/browser-searches")
                .header("Content-Type", "multipart/form-data; boundary=b")
                // Without a declared length, so the body goes out chunked
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
                .build();

        assertThat(status(request)).isEqualTo(415);
    }

    @Test
    void aChunkedFormPostIsNotReadPastTheCap() throws IOException, InterruptedException {
        byte[] body = ("a=" + "b".repeat(64 * 1024)).getBytes(StandardCharsets.US_ASCII);
        HttpRequest request = request("/api/browser-searches")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
                .build();

        assertThat(status(request)).isEqualTo(413);
    }

    @Test
    void aFormBodyOfAPutIsNotRead() throws IOException, InterruptedException {
        HttpRequest request = request("/api/admin/feeds/alerts")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-Admin-Token", "test-token")
                .PUT(HttpRequest.BodyPublishers.ofString("enabled=false"))
                .build();

        // The parameter comes from the query only, so it is missing
        assertThat(status(request)).isEqualTo(400);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private static int status(HttpRequest request) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
