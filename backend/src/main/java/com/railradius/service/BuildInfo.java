package com.railradius.service;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.zone.ZoneRulesProvider;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * When and from what a data file of the server was built (#156), in a JSON file next to it. The store and the track
 * network hold their format version and the hash of their inputs in their own header; this adds the build date and
 * the input names, which the header lacks. The hash ties the two together, so build info left over from another
 * build (a file rolled back without it) is noticed at startup without hashing the data file.
 *
 * @param sourceHash hex, as the data file's header holds it; for a file without one (the rail tiles, the untimed lines,
 *                   the station names), of the file itself
 * @param inputs     the files it was built from, by name
 * @param timeZones  the version of the time zone data it was built with ("2026f"); null where scripts wrote the info
 */
@Slf4j
record BuildInfo(Instant builtAt, String sourceHash, List<String> inputs, String timeZones) {

    private static final String SUFFIX = ".build.json";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Where the build info of this data file is. */
    static Path fileOf(Path dataFile) {
        return dataFile.resolveSibling(dataFile.getFileName() + SUFFIX);
    }

    /** Records that dataFile was just built from these inputs. */
    static void write(Path dataFile, byte[] sourceHash, List<Path> inputs) throws IOException {
        BuildInfo info = new BuildInfo(Instant.now(), HexFormat.of().formatHex(sourceHash),
                inputs.stream().map(input -> input.getFileName().toString()).toList(), timeZonesHere());
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(fileOf(dataFile).toFile(), info);
        } catch (JacksonException e) {
            throw new IOException("Could not write the build info of " + dataFile, e);
        }
    }

    /** Empty if infoFile is missing. */
    static Optional<BuildInfo> read(Path infoFile) throws IOException {
        if (!Files.isRegularFile(infoFile)) return Optional.empty();
        try {
            return Optional.of(JSON.readValue(infoFile.toFile(), BuildInfo.class));
        } catch (JacksonException e) {
            throw new IOException("Could not read the build info " + infoFile, e);
        }
    }

    /** Whether this is the build info of a file whose header holds this hash. */
    boolean isOf(byte[] headerHash) {
        return sourceHash.equalsIgnoreCase(HexFormat.of().formatHex(headerHash));
    }

    /** Logs the build info of dataFile, and WARNs when it belongs to another build than the file's header names. */
    static void log(Path dataFile, byte[] headerHash) {
        Path infoFile = fileOf(dataFile);
        Optional<BuildInfo> info = readLogged(infoFile);
        if (info.isEmpty()) return;
        if (info.get().isOf(headerHash)) {
            info.get().logAsOf(dataFile);
        } else {
            log.warn("{} is of another build than {}: it names inputs with hash {}, the file {}", infoFile, dataFile,
                    info.get().sourceHash(), HexFormat.of().formatHex(headerHash));
        }
    }

    /**
     * WARNs when a store was built with other time zone data than this JVM's. Its times were moved from the feeds'
     * clocks onto one with the first and are moved back with the second, so a country that changed its clocks in
     * between shows wrong times: Morocco an hour early from 2026b to 2026f.
     */
    static void checkTimeZones(Path store) {
        readLogged(fileOf(store)).filter(BuildInfo::hasOtherTimeZones).ifPresent(info ->
                log.warn("{} was built with time zone data {}, this Java has {}: times are wrong where a country "
                        + "changed its clocks in between. Build it again with the same version", store,
                        info.timeZones(), timeZonesHere()));
    }

    boolean hasOtherTimeZones() {
        return timeZones != null && !timeZones.equals(timeZonesHere());
    }

    private static String timeZonesHere() {
        return ZoneRulesProvider.getVersions(FeedClock.REFERENCE_ZONE.getId()).lastKey();
    }

    /** Logs the build info in infoFile, for data that has no header to check it against. */
    static void log(Path dataFile, Path infoFile) {
        readLogged(infoFile).ifPresent(info -> info.logAsOf(dataFile));
    }

    private static Optional<BuildInfo> readLogged(Path infoFile) {
        try {
            Optional<BuildInfo> info = read(infoFile);
            if (info.isEmpty()) log.info("No build info at {}", infoFile);
            return info;
        } catch (IOException e) {
            log.warn("Build info {} is not usable", infoFile, e);
            return Optional.empty();
        }
    }

    private void logAsOf(Path dataFile) {
        log.info("{} built {} from {} (hash {})", dataFile.getFileName(), builtAt, String.join(", ", inputs),
                sourceHash);
    }
}
