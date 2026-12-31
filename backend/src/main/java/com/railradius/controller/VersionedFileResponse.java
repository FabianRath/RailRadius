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
import java.util.Arrays;
import java.util.Optional;

/**
 * A gzipped file named by its version: it never changes, so browsers may keep it as long as caches allow. Sent gzipped
 * to every client, as browsers all take that, unless a Brotli file of it is there for a client that takes that.
 */
final class VersionedFileResponse {

    /** For what is named by its version and so never changes. */
    static final CacheControl A_YEAR = CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable();
    static final String GZIP = "gzip";
    private static final String BROTLI = "br";

    private VersionedFileResponse() {
    }

    /** 404 without a file, which is any version but a current one. */
    static ResponseEntity<Resource> of(Optional<Path> file, MediaType type) throws IOException {
        if (file.isEmpty()) return ResponseEntity.notFound().build();
        return encoded(ResponseEntity.ok(), file.get(), GZIP, type);
    }

    /**
     * As {@link #of}, but sends the Brotli file where there is one and the client's Accept-Encoding takes it. Each
     * encoding has its own ETag, the version with its name, and caches keep them apart (Vary).
     */
    static ResponseEntity<Resource> negotiated(Optional<Path> gzipped, Optional<Path> brotli, String version,
                                               String acceptEncoding, MediaType type) throws IOException {
        if (gzipped.isEmpty()) return ResponseEntity.notFound().build();
        boolean takesBrotli = brotli.isPresent() && takes(acceptEncoding, BROTLI);
        String encoding = takesBrotli ? BROTLI : GZIP;
        ResponseEntity.BodyBuilder response = ResponseEntity.ok()
                .varyBy(HttpHeaders.ACCEPT_ENCODING)
                .eTag(version + "-" + encoding);
        return encoded(response, takesBrotli ? brotli.get() : gzipped.get(), encoding, type);
    }

    private static ResponseEntity<Resource> encoded(ResponseEntity.BodyBuilder response, Path file, String encoding,
                                                    MediaType type) throws IOException {
        return response
                .header(HttpHeaders.CONTENT_ENCODING, encoding)
                .cacheControl(A_YEAR)
                .contentType(type)
                .contentLength(Files.size(file))
                .body(new FileSystemResource(file));
    }

    /** Whether the header names the encoding and does not refuse it with a weight of 0. */
    private static boolean takes(String acceptEncoding, String encoding) {
        return Arrays.stream(acceptEncoding.split(","))
                .map(named -> named.replace(" ", "").split(";", 2))
                .anyMatch(named -> named[0].equalsIgnoreCase(encoding)
                        && (named.length == 1 || !named[1].matches("q=0(\\.0*)?")));
    }
}
