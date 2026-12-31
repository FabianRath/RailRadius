package com.railradius.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

    @Test
    void isNotFoundWithoutAFile() throws IOException {
        assertThat(VersionedFileResponse.of(Optional.empty(), MediaType.APPLICATION_JSON).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
