package com.railradius;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

// A real server: which file goes out is up to the resource handlers and what Spring is configured to put before them.
// The .br files here hold other text than their files, so it shows which of the two was sent
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class BrotliFilesTest {

    @TempDir
    static Path frontend;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void serveTheTestsFrontend(DynamicPropertyRegistry registry) throws IOException {
        for (String file : new String[] {"index.html", "js/main.js", "engine/search.wasm", "vendor/v2/map.mjs"}) {
            Path path = frontend.resolve(file);
            Files.createDirectories(path.getParent());
            Files.writeString(path, "plain " + file);
            Files.writeString(path.resolveSibling(path.getFileName() + ".br"), "brotli " + file);
        }
        Files.writeString(frontend.resolve("plain.js"), "no br beside it");
        registry.add("spring.web.resources.static-locations", () -> frontend.toUri().toString());
    }

    @Test
    void aBrowserThatTakesBrotliGetsTheBrFileUnderTheFilesOwnHeaders() throws Exception {
        for (String[] file : new String[][] {{"/", "index.html", "text/html"},
                {"/landscape", "index.html", "text/html"}, {"/graph", "index.html", "text/html"},
                {"/js/main.js", "js/main.js", "text/javascript"},
                {"/engine/search.wasm", "engine/search.wasm", "application/wasm"},
                {"/vendor/v2/map.mjs", "vendor/v2/map.mjs", "text/javascript"}}) {
            HttpResponse<String> response = get(file[0], "gzip, deflate, br");

            assertThat(response.body()).as(file[0]).isEqualTo("brotli " + file[1]);
            assertThat(header(response, "Content-Encoding")).as(file[0]).isEqualTo("br");
            assertThat(header(response, "Content-Type")).as(file[0]).startsWith(file[2]);
            assertThat(header(response, "Vary")).as(file[0]).containsIgnoringCase("accept-encoding");
            assertThat(header(response, "Content-Security-Policy")).as(file[0]).startsWith("default-src 'self'");
            assertThat(header(response, "Cross-Origin-Embedder-Policy")).as(file[0]).isEqualTo("require-corp");
            assertThat(header(response, "Cache-Control")).as(file[0])
                    .isEqualTo(file[0].startsWith("/vendor/") ? "max-age=31536000, public, immutable" : "no-cache");
        }
    }

    @Test
    void aBrowserWithoutBrotliAndAFileWithoutABrFileGetTheFileItself() throws Exception {
        for (String path : new String[] {"/js/main.js", "/vendor/v2/map.mjs"}) {
            HttpResponse<String> response = get(path, "gzip, deflate");

            assertThat(response.body()).as(path).isEqualTo("plain " + path.substring(1));
            assertThat(header(response, "Content-Encoding")).as(path).isEmpty();
        }
        assertThat(get("/plain.js", "br").body()).isEqualTo("no br beside it");
    }

    private HttpResponse<String> get(String path, String acceptEncoding) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Accept", "text/html,*/*")
                .header("Accept-Encoding", acceptEncoding)
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse("");
    }
}
