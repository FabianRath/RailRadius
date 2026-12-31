package com.railradius.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class VersionedFileResponseTest {

    @TempDir
    Path tempDir;

    @Test
    void sendsAFileAsGzippedAndToBeKeptForAYear() throws IOException {
        Path file = Files.writeString(tempDir.resolve("file.json.gz"), "gzipped");

        ResponseEntity<Resource> response = VersionedFileResponse.of(Optional.of(file), MediaType.APPLICATION_JSON);

        HttpHeaders headers = response.getHeaders();
        assertThat(headers.getFirst(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
        assertThat(headers.getCacheControl()).isEqualTo("max-age=31536000, public, immutable");
        assertThat(headers.getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(headers.getContentLength()).isEqualTo(7);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"gzip, deflate, br, zstd|br", "br;q=0.5|br", "gzip, deflate|gzip",
            "gzip, br;q=0|gzip", "gzip, br; q=0.000|gzip", "''|gzip"})
    void sendsBrotliToAClientThatTakesIt(String acceptEncoding, String encoding) throws IOException {
        Path gzipped = Files.writeString(tempDir.resolve("file.bin.gz"), "gzipped");
        Path brotli = Files.writeString(tempDir.resolve("file.bin.br"), "br");

        ResponseEntity<Resource> response = VersionedFileResponse.negotiated(Optional.of(gzipped), Optional.of(brotli),
                "0123", acceptEncoding, MediaType.APPLICATION_OCTET_STREAM);

        HttpHeaders headers = response.getHeaders();
        assertThat(headers.getFirst(HttpHeaders.CONTENT_ENCODING)).isEqualTo(encoding);
        assertThat(headers.getContentLength()).isEqualTo(encoding.equals("br") ? 2 : 7);
        assertThat(headers.getETag()).isEqualTo("\"0123-" + encoding + "\"");
        assertThat(headers.getVary()).containsExactly(HttpHeaders.ACCEPT_ENCODING);
        assertThat(headers.getCacheControl()).isEqualTo("max-age=31536000, public, immutable");
    }

    @Test
    void sendsGzipWhereThereIsNoBrotliFile() throws IOException {
        Path gzipped = Files.writeString(tempDir.resolve("file.bin.gz"), "gzipped");

        ResponseEntity<Resource> response = VersionedFileResponse.negotiated(Optional.of(gzipped), Optional.empty(),
                "0123", "gzip, br", MediaType.APPLICATION_OCTET_STREAM);

        assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
    }

    @Test
    void isNotFoundWithoutAFile() throws IOException {
        assertThat(VersionedFileResponse.of(Optional.empty(), MediaType.APPLICATION_JSON).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
