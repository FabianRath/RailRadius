package com.railradius.service;

import com.railradius.dto.StationSanityReport;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** The {@link StationSanity} report of a load from the zips, in a file next to that load's store file. */
@Slf4j
final class SanityReportFile {

    private static final String STORE_SUFFIX = ".bin";
    private static final String REPORT_SUFFIX = "-sanity.json";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path file;

    private SanityReportFile(Path file) {
        this.file = file;
    }

    static SanityReportFile beside(Path store) {
        String name = store.getFileName().toString();
        String base = name.endsWith(STORE_SUFFIX) ? name.substring(0, name.length() - STORE_SUFFIX.length()) : name;
        return new SanityReportFile(store.resolveSibling(base + REPORT_SUFFIX));
    }

    void save(StationSanityReport report) {
        try {
            Files.createDirectories(file.getParent());
            JSON.writeValue(file.toFile(), report);
        } catch (IOException | JacksonException e) {
            log.warn("Station sanity report not written to {}", file, e);
        }
    }

    /** The report written last; an empty one if there is none or it can't be read. */
    StationSanityReport load() {
        if (Files.exists(file)) {
            try {
                return JSON.readValue(file.toFile(), StationSanityReport.class);
            } catch (JacksonException e) {
                log.warn("Station sanity report {} not readable", file, e);
            }
        }
        return StationSanityReport.builder()
                .overrides(List.of()).unusedOverrides(List.of()).flagged(List.of()).removed(List.of()).build();
    }
}
