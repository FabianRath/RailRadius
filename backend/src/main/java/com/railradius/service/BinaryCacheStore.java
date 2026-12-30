package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.PartFiles;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads and writes what the app serves as one {@link BinaryBlocks} file (S20), laid out by {@link StoreLayout}. Reading
 * it takes well under a second, where parsing the zips takes minutes. It is written after each load of the zips; its
 * hash is that of the zips it was built from, so a server's file can be traced to them.
 */
@Component
@Slf4j
public class BinaryCacheStore {

    static final String FILE_SETTING = "${railradius.gtfs.store-file:data/gtfs-store.bin}";

    private static final long BYTES_PER_MB = 1024 * 1024;
    private static final String HASH_ALGORITHM = "SHA-256";

    private final Path file;

    BinaryCacheStore(@Value(FILE_SETTING) String storeFile) {
        this.file = Path.of(storeFile).toAbsolutePath();
    }

    /**
     * What the file holds. tripInfos.get(i) belongs to the store's trip i; feeds are sorted by source. The stations
     * have their feeds' names, by which stops are matched; {@code displayNames} holds, by station ID, the name to show
     * where it is another one ({@link StationDisplayNames}).
     */
    record BinaryCacheData(List<Station> stations, Map<String, Set<String>> translatedNames,
                           Map<String, String> displayNames, TripInfos tripInfos, List<FeedTimespan> feeds,
                           TimetableStore store) {

        BinaryCacheData withDisplayNames(Map<String, String> names) {
            return new BinaryCacheData(stations, translatedNames, names, tripInfos, feeds, store);
        }
    }

    /** Empty if the file is missing, and with a WARN if it has another format version or can't be read. */
    Optional<BinaryCacheData> load() {
        if (!Files.exists(file)) {
            log.info("No binary cache file at {}", file);
            return Optional.empty();
        }
        long startMs = System.currentTimeMillis();
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(file, StoreLayout.FORMAT_VERSION)) {
            BinaryCacheData data = StoreLayout.read(in);
            in.checkAllRead();
            log.info("Binary cache read in {} ms ({} MB, built from the zips with {} {})",
                    System.currentTimeMillis() - startMs, Files.size(file) / BYTES_PER_MB, HASH_ALGORITHM,
                    HexFormat.of().formatHex(in.hash()));
            BuildInfo.logStore(file, in.hash());
            return Optional.of(data);
        } catch (Exception e) {
            log.warn("Binary cache {} is not usable", file, e);
            return Optional.empty();
        }
    }

    /**
     * Writes the data with the hash of inputFiles, the zips it comes from (in this order). Logs a failure. The file
     * takes the place of the one before only after {@code check}, which throws if the data must not be used.
     */
    void save(BinaryCacheData data, List<Path> inputFiles, ZipsHash zipsHash, Runnable check) {
        Path part = PartFiles.partOf(file);
        long startMs = System.currentTimeMillis();
        Optional<byte[]> hash = writePart(data, inputFiles, zipsHash, part);
        try {
            check.run();
        } catch (RuntimeException | Error e) {
            delete(part);
            throw e;
        }
        if (hash.isEmpty()) return;
        try {
            // A server never sees a half-written file
            PartFiles.moveOver(part, file);
            BuildInfo.write(file, hash.get(), inputFiles);
            log.info("Binary cache saved to {} in {} ms ({} MB)", file, System.currentTimeMillis() - startMs,
                    Files.size(file) / BYTES_PER_MB);
        } catch (Exception e) {
            log.error("Failed to save the binary cache to {}", file, e);
        }
    }

    /** Returns the hash in the file's header; empty if the file could not be written, which is logged. */
    private Optional<byte[]> writePart(BinaryCacheData data, List<Path> inputFiles, ZipsHash zipsHash, Path part) {
        try {
            Files.createDirectories(file.getParent());
            byte[] hash = zipsHash.of(inputFiles);
            try (BinaryBlocks.Writer out = new BinaryBlocks.Writer(part, StoreLayout.FORMAT_VERSION, hash)) {
                StoreLayout.write(data, out);
            }
            return Optional.of(hash);
        } catch (Exception e) {
            log.error("Failed to write the binary cache {}", part, e);
            // On a full disk it would keep the space it filled
            delete(part);
            return Optional.empty();
        }
    }

    void delete() {
        if (delete(file)) log.info("Binary cache deleted");
        delete(BuildInfo.fileOf(file));
    }

    private static boolean delete(Path path) {
        try {
            return Files.deleteIfExists(path);
        } catch (IOException e) {
            log.error("Failed to delete {}", path, e);
            return false;
        }
    }

    String path() {
        return file.toString();
    }

    boolean exists() {
        return Files.exists(file);
    }

    /** 0 if the file is missing. */
    long sizeMb() {
        return file.toFile().length() / BYTES_PER_MB;
    }

    /** Only the stations of a store file, for a build tool that needs no timetable (#247). */
    static List<Station> readStations(Path file) throws IOException {
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(file, StoreLayout.FORMAT_VERSION)) {
            return StoreLayout.readStations(in, StringTable.readFrom(in));
        }
    }
}
