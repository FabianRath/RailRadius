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
 * A file named by its version: it never changes, so browsers may keep it as long as caches allow. A gzipped one is
 * sent gzipped to every client, as browsers all take that.
 */
final class VersionedFileResponse {

    /** For what is named by its version and so never changes. */
    static final CacheControl A_YEAR = CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable();
    static final String GZIP = "gzip";

    private VersionedFileResponse() {
    }

    /** The gzipped file; 404 without one, which is any version but a current one. */
    static ResponseEntity<Resource> of(Optional<Path> file, MediaType type) throws IOException {
        return respond(file, type, true);
    }

    /** The same for a file that is not gzipped. */
    static ResponseEntity<Resource> plain(Optional<Path> file, MediaType type) throws IOException {
        return respond(file, type, false);
    }

    private static ResponseEntity<Resource> respond(Optional<Path> file, MediaType type, boolean gzipped)
            throws IOException {
        if (file.isEmpty()) return ResponseEntity.notFound().build();
        ResponseEntity.BodyBuilder response = ResponseEntity.ok();
        if (gzipped) response.header(HttpHeaders.CONTENT_ENCODING, GZIP);
        return response
                .cacheControl(A_YEAR)
                .contentType(type)
                .contentLength(Files.size(file.get()))
                .body(new FileSystemResource(file.get()));
    }
}
