package com.railradius.service;

import com.railradius.util.GtfsTime;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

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
 * @param timeZones  the version of the time zone data it was built with ("2026f"); null in info written before the
 *                   version was recorded
 */
@Slf4j
record BuildInfo(Instant builtAt, String sourceHash, List<String> inputs, String timeZones) {

    private static final String SUFFIX = ".build.json";
    private static final JsonMapper JSON = JsonMapper.shared();

    /** Where the build info of this data file is. */
    static Path fileOf(Path dataFile) {
        return dataFile.resolveSibling(dataFile.getFileName() + SUFFIX);
    }

    /** Records that dataFile was just built from these inputs. */
    static void write(Path dataFile, byte[] sourceHash, List<Path> inputs) throws IOException {
        BuildInfo info = new BuildInfo(Instant.now(), HexFormat.of().formatHex(sourceHash),
                inputs.stream().map(input -> input.getFileName().toString()).toList(), timeZonesHere());
        JsonFiles.write(JSON.writerWithDefaultPrettyPrinter(), info, fileOf(dataFile));
    }

    /** Empty if infoFile is missing. */
    static Optional<BuildInfo> read(Path infoFile) throws IOException {
        if (!Files.isRegularFile(infoFile)) return Optional.empty();
        return Optional.of(JsonFiles.read(JSON, infoFile, BuildInfo.class));
    }

    /** Whether this is the build info of a file whose header holds this hash. */
    boolean isOf(byte[] headerHash) {
        return sourceHash.equalsIgnoreCase(HexFormat.of().formatHex(headerHash));
    }

    /** Logs the build info of dataFile, and WARNs when it belongs to another build than the file's header names. */
    static void log(Path dataFile, byte[] headerHash) {
        readLogged(fileOf(dataFile)).ifPresent(info -> info.logAgainst(dataFile, headerHash));
    }

    /**
     * {@link #log} for the store, and WARNs when it was built with other time zone data than this JVM's. Its times were
     * moved from the feeds' clocks onto one with the first and are moved back with the second, so a country that
     * changed its clocks in between shows wrong times: Morocco an hour early from 2026b to 2026f.
     */
    static void logStore(Path store, byte[] headerHash) {
        readLogged(fileOf(store)).ifPresent(info -> {
            info.logAgainst(store, headerHash);
            if (!info.hasOtherTimeZones()) return;
            log.warn("{} was built with time zone data {}, this Java has {}: times are wrong where a country "
                    + "changed its clocks in between. Build it again with the same version", store, info.timeZones(),
                    timeZonesHere());
        });
    }

    private void logAgainst(Path dataFile, byte[] headerHash) {
        if (isOf(headerHash)) {
            logAsOf(dataFile);
        } else {
            log.warn("{} is of another build than {}: it names inputs with hash {}, the file {}", fileOf(dataFile),
                    dataFile, sourceHash, HexFormat.of().formatHex(headerHash));
        }
    }

    boolean hasOtherTimeZones() {
        return timeZones != null && !timeZones.equals(timeZonesHere());
    }

    private static String timeZonesHere() {
        return ZoneRulesProvider.getVersions(GtfsTime.REFERENCE_ZONE.getId()).lastKey();
    }

    /** Logs the build info of dataFile, which has no header to check it against. */
    static void logUnchecked(Path dataFile) {
        readLogged(fileOf(dataFile)).ifPresent(info -> info.logAsOf(dataFile));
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
