package com.railradius.controller;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

// A real server, as Tomcat's compression must leave the gzipped labels alone, which MockMvc would not show
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class StationLabelsEndpointTest {

    private static final String PATH = "/api/station-labels";
    private static final String NO_DATA = "[]";

    @LocalServerPort
    int port;

    @Test
    void aClientTakingGzipGetsTheLabelsGzippedOnce() throws Exception {
        HttpResponse<byte[]> response = get("gzip, deflate, br", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Encoding")).hasValue("gzip");
        assertThat(gunzip(response.body())).isEqualTo(NO_DATA);
    }

    @Test
    void aClientWithoutGzipGetsPlainJson() throws Exception {
        HttpResponse<byte[]> response = get(null, null);

        assertThat(response.headers().firstValue("Content-Encoding")).isEmpty();
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo(NO_DATA);
    }

    @Test
    void aBrowserThatHasTheLabelsGetsNotModified() throws Exception {
        String etag = get("gzip", null).headers().firstValue("ETag").orElseThrow();

        HttpResponse<byte[]> again = get("gzip", etag);

        assertThat(again.statusCode()).isEqualTo(304);
        assertThat(again.body()).isEmpty();
    }

    @Test
    void aRegionWithoutStationsIsNotFound() throws Exception {
        HttpResponse<byte[]> response = get(PATH + "?region=europe", "gzip", null);

        assertThat(response.statusCode()).isEqualTo(404);
    }

    private HttpResponse<byte[]> get(String acceptEncoding, String ifNoneMatch)
            throws IOException, InterruptedException {
        return get(PATH, acceptEncoding, ifNoneMatch);
    }

    private HttpResponse<byte[]> get(String path, String acceptEncoding, String ifNoneMatch)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (acceptEncoding != null) request.header("Accept-Encoding", acceptEncoding);
        if (ifNoneMatch != null) request.header("If-None-Match", ifNoneMatch);
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    private static String gunzip(byte[] gzipped) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
