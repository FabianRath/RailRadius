package com.railradius;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class MailHealthTest {

    private static final int ACCEPT_TIMEOUT_MS = 200;
    // Stands in for the SMTP server: connections wait in its backlog until accepted
    private static ServerSocket mailServer;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void mailHost(DynamicPropertyRegistry registry) throws IOException {
        mailServer = new ServerSocket(0, 0, InetAddress.getLoopbackAddress());
        mailServer.setSoTimeout(ACCEPT_TIMEOUT_MS);
        registry.add("spring.mail.host", () -> mailServer.getInetAddress().getHostAddress());
        registry.add("spring.mail.port", mailServer::getLocalPort);
    }

    @AfterAll
    static void close() throws IOException {
        mailServer.close();
    }

    // The health answer is public: asking for it must not make the server log in anywhere
    @Test
    void aHealthRequestDoesNotConnectToTheMailServer() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                .build();

        try (HttpClient client = HttpClient.newHttpClient()) {
            assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        }

        assertThatThrownBy(mailServer::accept).isInstanceOf(SocketTimeoutException.class);
    }
}
