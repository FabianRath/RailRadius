package com.railradius.controller;

import com.railradius.dto.MapNames;
import com.railradius.service.MapNamesStore;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * The files of station names by area (#481), outside /api: static map data, not part of the public API. Their address
 * holds their version, so browsers keep them for a year.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping(MapNamesController.PATH)
public class MapNamesController {

    public static final String PATH = "/tiles/names/";

    private final MapNamesStore mapNamesStore;

    /** 204 while the files are built (not 404, which the browser would log as an error). */
    @GetMapping("/files.json")
    public ResponseEntity<MapNames> current() {
        return mapNamesStore.currentVersion()
                .map(version -> ResponseEntity.ok().cacheControl(CacheControl.noCache())
                        .body(new MapNames(PATH + version + "/")))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @GetMapping("/{version}/{region}/{name}")
    public ResponseEntity<Resource> file(@PathVariable String version, @PathVariable String region,
                                         @PathVariable String name) throws IOException {
        Optional<Path> file = mapNamesStore.file(version, region, name);
        return name.endsWith(".json") ? VersionedFileResponse.of(file, MediaType.APPLICATION_JSON)
                : VersionedFileResponse.plain(file, MediaType.APPLICATION_OCTET_STREAM);
    }
}
