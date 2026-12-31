package com.railradius.controller;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/**
 * A gzipped file named by its version: it never changes, so browsers may keep it as long as caches allow. Sent gzipped
 * to every client, as browsers all take that.
 */
final class VersionedFileResponse {

    private static final Duration MAX_AGE = Duration.ofDays(365);
    static final String GZIP = "gzip";

    private VersionedFileResponse() {
    }

    /** 404 without a file, which is any version but a current one. */
    static ResponseEntity<Resource> of(Optional<Path> file, MediaType type) throws IOException {
        if (file.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_ENCODING, GZIP)
                .cacheControl(CacheControl.maxAge(MAX_AGE).cachePublic().immutable())
                .contentType(type)
                .contentLength(Files.size(file.get()))
                .body(new FileSystemResource(file.get()));
    }
}
