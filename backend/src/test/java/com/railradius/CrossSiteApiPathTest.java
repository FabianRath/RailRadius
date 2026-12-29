package com.railradius;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

// A real server, as it is Tomcat that makes the path the filter goes by
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CrossSiteApiPathTest {

    @LocalServerPort
    int port;

    // The filter and the handlers go by the same path
    @Test
    void anotherSitesRequestIsRefusedHoweverTheApiPathIsSpelled() throws IOException, InterruptedException {
        for (String path : new String[] {"/api/stats", "/%61pi/stats", "/a%70i/stats", "/api/st%61ts",
                "/api;x/stats"}) {
            assertThat(status(path, "cross-site")).as(path).isEqualTo(403);
        }
        assertThat(status("/%61pi/stats", "same-origin")).isEqualTo(200);
    }

    private int status(String path, String secFetchSite) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Sec-Fetch-Site", secFetchSite)
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
