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

// The environment of the other Spring tests, so that they all share one context
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class LandscapeEndpointTest {

    @LocalServerPort
    int port;

    @Test
    void thereIsNoLandscapeWithoutTimetables() throws Exception {
        assertThat(status("/api/landscape")).isEqualTo(404);
        assertThat(status("/api/landscape/0123456789abcdef.bin")).isEqualTo(404);
        assertThat(status("/api/landscape/0123456789abcdef.json")).isEqualTo(404);
    }

    private int status(String path) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
