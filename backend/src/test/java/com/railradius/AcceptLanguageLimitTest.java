package com.railradius;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

// A real server, as the limit is Tomcat's: MockMvc would not parse the header the way the connector does
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AcceptLanguageLimitTest {

    private static final String PATH = "/api/stats";

    @LocalServerPort
    int port;

    // #179: Opera sent more than Tomcat's default of 10 and got a 500 for every request
    @Test
    void aBrowserWithFiftyLanguagesGetsTheSameAnswerAsOneWithout() throws IOException, InterruptedException {
        String fiftyLanguages = IntStream.range(0, 50)
                .mapToObj(i -> String.format("x%02d;q=0.%d", i, 9 - i % 9))
                .collect(Collectors.joining(","));

        assertThat(status(fiftyLanguages)).isEqualTo(status(null)).isNotEqualTo(500);
    }

    private int status(String acceptLanguage) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH));
        if (acceptLanguage != null) request.header("Accept-Language", acceptLanguage);
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
