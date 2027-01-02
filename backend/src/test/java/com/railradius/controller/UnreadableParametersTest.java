package com.railradius.controller;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

// A real server, as Tomcat decodes the parameters: MockMvc takes them as they are. Reads Tomcat's log, which other
// classes write to
@Isolated
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class UnreadableParametersTest {

    private final Logger tomcat = (Logger) LoggerFactory.getLogger("org.apache.catalina.core.ContainerBase");
    private final ListAppender<ILoggingEvent> failures = new ListAppender<>();

    @LocalServerPort
    int port;

    @BeforeEach
    void listen() {
        failures.start();
        tomcat.addAppender(failures);
    }

    @AfterEach
    void stopListening() {
        tomcat.detachAppender(failures);
    }

    // %E4 is "ä" in Latin-1, which is no character in UTF-8
    @ParameterizedTest
    @ValueSource(strings = {"/api/stations/search?q=M%E4rz", "/api/stations/search?q=Wien&%E4=1",
            "/api/reachability/stations?stationId=M%E4rz&maxTransfers=1", "/api/station-names?lang=%E4"})
    void bytesThatAreNoCharacterAreABadRequestNotAFailureOfTheApp(String path)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();

        try (HttpClient client = HttpClient.newHttpClient()) {
            assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(400);
        }
        assertThat(failures.list).isEmpty();
    }
}
