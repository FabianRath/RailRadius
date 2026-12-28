package com.railradius.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * One layer of the rail tiles as a PMTiles archive of its own, built by Planetiler in a process of its own and kept in
 * the work folder: built again only when its source, its schema, Planetiler or an option changed.
 *
 * @param sourceName how the schema names the source, for Planetiler's {@code --<name>_path}
 * @param heap       of Planetiler's JVM ("6g"), which does not change the tiles
 */
@Slf4j
record PlanetilerLayer(Path planetilerJar, Path schema, String sourceName, Path source, String boundsDeg, String heap) {

    private static final String PART_SUFFIX = ".part";
    private static final String LOG_SUFFIX = ".log";
    private static final String TEMP_SUFFIX = ".tmp";
    // The tiles are stored gzipped, as the backend sends them (Content-Encoding: gzip)
    private static final List<String> OPTIONS = List.of("--tile_compression=gzip", "--storage=mmap");

    /** Brings the archive up to date. Planetiler's own check stops the run when the memory or disk is too small. */
    void build(Path archive) throws IOException {
        BuildStamp stamp = BuildStamp.of(PlanetilerLayer.class).value("options", OPTIONS).value("bounds", boundsDeg)
                .files(List.of(planetilerJar, schema, source));
        if (stamp.isOf(List.of(archive), LocalDate.now())) {
            log.info("Tile layer {} is up to date", archive);
            return;
        }
        long startMs = System.currentTimeMillis();
        Path part = archive.resolveSibling(archive.getFileName() + PART_SUFFIX);
        Path logFile = archive.resolveSibling(archive.getFileName() + LOG_SUFFIX);
        Path temp = archive.resolveSibling(archive.getFileName() + TEMP_SUFFIX);
        Files.deleteIfExists(part);
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx" + heap,
                "-jar", planetilerJar.toString(), "generate-custom", "--schema=" + schema,
                "--" + sourceName + "_path=" + source, "--bounds=" + boundsDeg,
                // As a URI, or a drive letter would pass for its scheme; the format is named as .part is no extension
                // Planetiler knows
                "--output=" + part.toUri() + "?format=pmtiles", "--tmpdir=" + temp));
        command.addAll(OPTIONS);
        int exitCode = run(new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(logFile.toFile()));
        FileSystemUtils.deleteRecursively(temp);
        if (exitCode != 0) throw new IOException("Planetiler failed with " + exitCode + ", see " + logFile);
        Files.move(part, archive, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        stamp.write(List.of(archive), LocalDate.MAX);
        log.info("Tile layer {} built in {} s", archive, (System.currentTimeMillis() - startMs) / 1000);
    }

    private static int run(ProcessBuilder planetiler) throws IOException {
        Process process = planetiler.start();
        // Not left behind, writing into the work folder, when the build ends before it
        Runtime.getRuntime().addShutdownHook(new Thread(process::destroyForcibly));
        try {
            return process.waitFor();
        } catch (InterruptedException e) {
            process.destroy();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while Planetiler ran", e);
        }
    }
}
