package com.railradius.controller;

import com.railradius.dto.LandscapeInfo;
import com.railradius.service.LandscapeStore;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/** The landscape's terrain, built ahead (#464). */
@RestController
@RequestMapping("/api/landscape")
@RequiredArgsConstructor
public class LandscapeController {

    private final LandscapeStore landscapeStore;

    /** 404 while the files are built, without timetables or without trains in Europe. */
    @GetMapping
    public ResponseEntity<LandscapeInfo> landscape() {
        return ResponseEntity.of(landscapeStore.current());
    }

    /** The gzipped heights of that version; 404 for any version but the served graph's. */
    @GetMapping("/{version}" + LandscapeStore.HEIGHTS_SUFFIX)
    public ResponseEntity<Resource> heights(@PathVariable String version) throws IOException {
        return VersionedFileResponse.of(landscapeStore.heights(version), MediaType.APPLICATION_OCTET_STREAM);
    }

    /** The gzipped stations and tracks of that version; 404 for any version but the served graph's. */
    @GetMapping("/{version}" + LandscapeStore.STATIONS_SUFFIX)
    public ResponseEntity<Resource> stations(@PathVariable String version) throws IOException {
        return VersionedFileResponse.of(landscapeStore.stations(version), MediaType.APPLICATION_JSON);
    }
}
