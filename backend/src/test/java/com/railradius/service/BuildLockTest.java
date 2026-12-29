package com.railradius.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

// Each test waits for seconds on a second JVM of its own, so they wait side by side
@Execution(ExecutionMode.CONCURRENT)
class BuildLockTest {

    private static final Duration LONG_ENOUGH_TO_FAIL = Duration.ofSeconds(2);

    @TempDir
    Path tempDir;

    private Process holder;

    @AfterEach
    void endHolder() throws InterruptedException {
        if (holder != null) holder.destroyForcibly().waitFor();
    }

    /** Holds the file's lock until it is killed: a build tool whose script is gone. */
    public static void main(String[] args) throws IOException {
        try (FileChannel lock = BuildLock.hold(Path.of(args[0]))) {
            System.out.println("held");
            System.in.read();
        }
    }

    @Test
    void theLockLastsAsLongAsTheProcessThatHoldsIt() throws Exception {
        Path result = tempDir.resolve("network.bin");
        holdInAnotherProcess(result);
        CompletableFuture<Void> second = inBackground(() -> BuildLock.hold(result).close());

        assertThat(second).as("held by a live process").failsWithin(LONG_ENOUGH_TO_FAIL)
                .withThrowableOfType(TimeoutException.class);
        holder.destroyForcibly().waitFor();

        assertThat(second).succeedsWithin(Duration.ofSeconds(30));
    }

    @Test
    void theTrackNetworkIsBuiltByOneProcessAtATime() throws Exception {
        assertWaits("rail-tracks.bin", result -> TrackNetworkExtract.main(
                new String[] {result, missing("extract.osm.pbf")}));
    }

    @Test
    void theStationNamesAreBuiltByOneProcessAtATime() throws Exception {
        assertWaits("station-names.json", result -> StationNameSources.main(
                new String[] {missing("titles.json"), result, "de", missing("names.osm.pbf")}));
    }

    @Test
    void theRailTilesAreBuiltByOneProcessAtATime() throws Exception {
        assertWaits("rail-tiles.pmtiles", this::buildTiles);
    }

    /** Another work folder, with its own extract, that serves the same data folder is kept out by the tiles' lock. */
    @Test
    void theFilesKeptNextToAnExtractAreWrittenByOneProcessAtATime() throws Exception {
        assertWaits("extract.osm.pbf", ignored -> buildTiles(tempDir.resolve("other.pmtiles").toString()));
    }

    private void buildTiles(String tiles) throws Exception {
        RailTilesBuild.main(new String[] {missing("store.bin"), missing("extract.osm.pbf"), missing("planetiler.jar"),
            "0,0,1,1", "1g", tiles, missing("lines.json")});
    }

    private interface Tool {
        void run(String result) throws Exception;
    }

    private interface Work {
        void run() throws Exception;
    }

    /** With missing inputs the tool fails at once, unless it waits for the lock first. */
    private void assertWaits(String locked, Tool tool) throws Exception {
        Path result = tempDir.resolve(locked);
        holdInAnotherProcess(result);
        CompletableFuture<Void> build = inBackground(() -> tool.run(result.toString()));

        assertThat(build).as("while another process holds " + locked).failsWithin(LONG_ENOUGH_TO_FAIL)
                .withThrowableOfType(TimeoutException.class);
        holder.destroyForcibly().waitFor();

        assertThat(build).as("the inputs are missing").failsWithin(Duration.ofSeconds(30));
    }

    private String missing(String file) {
        return tempDir.resolve(file).toString();
    }

    private static CompletableFuture<Void> inBackground(Work work) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                work.run();
                done.complete(null);
            } catch (Throwable e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    private void holdInAnotherProcess(Path result) throws IOException {
        holder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), BuildLockTest.class.getName(), result.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        BufferedReader out = holder.inputReader();
        String line = out.readLine();
        while (line != null && !line.equals("held")) line = out.readLine();
        assertThat(line).as("the other process holds the lock").isEqualTo("held");
    }
}
