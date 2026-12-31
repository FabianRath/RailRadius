package com.railradius.service;

import com.railradius.dto.BrowserDataInfo;
import com.railradius.dto.BrowserDataPacked;
import com.railradius.dto.BrowserDataRegion;
import com.railradius.dto.BrowserDataUpdate;
import com.railradius.util.ContentVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BrowserDataManifestTest {

    private static final byte[] ENGINE = {0, 'a', 's', 'm', 1};
    private static final byte[] NEW_ENGINE = {0, 'a', 's', 'm', 2};

    @TempDir
    Path tempDir;

    @Test
    void namesEachRegionsDataFileTheEngineAndTheServersToday() throws IOException {
        TransitGraph graph = GtfsTestFixtures.loadWithWorldBorders(tempDir.resolve("load"), "alpha", "beta",
                "testamerica");
        BrowserDataStore store = builtStore(graph);
        writeEngine(ENGINE, 1);

        BrowserDataInfo info = manifest(store, graph).current().orElseThrow();

        assertThat(info.getRegions()).extracting(BrowserDataRegion::getRegion)
                .containsExactly("europe", "north-america");
        for (BrowserDataRegion region : info.getRegions()) {
            BrowserDataStore.Published published = store.current().stream()
                    .filter(file -> file.region().equals(region.getRegion())).findFirst().orElseThrow();
            assertThat(region.getVersion()).isEqualTo(published.version());
            assertThat(region.getPath()).isEqualTo("/api/browser-data/" + published.version() + ".bin");
            assertThat(region.getSizeBytes()).isEqualTo(published.sizeBytes());
            assertThat(region.getBounds()).isEqualTo(published.bounds());
            String packedPath = "/api/browser-data/" + published.packed().packed().version() + ".pack";
            assertThat(region.getPacked())
                    .isEqualTo(new BrowserDataPacked(packedPath, published.packed().packed().sizeBytes(), List.of()));
            assertThat(manifest(store, graph).packedFile(published.packed().packed().version()))
                    .contains(published.packed().packed().file());
        }
        assertThat(info.getEngineVersion()).isEqualTo(ContentVersion.of(ENGINE));
        assertThat(info.getToday()).isEqualTo(LocalDate.ofEpochDay(graph.todayEpochDay()).toString());
        // A page cached before the regions reads only the top-level fields
        BrowserDataRegion europe = info.getRegions().getFirst();
        assertThat(europe.getRegion()).isEqualTo("europe");
        assertThat(info.getVersion()).isEqualTo(europe.getVersion());
        assertThat(info.getPath()).isEqualTo(europe.getPath());
        assertThat(info.getSizeBytes()).isEqualTo(europe.getSizeBytes());
    }

    @Test
    void namesAnUpdateFromEachVersionPublishedBefore() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "alpha");
        BrowserDataStore store = builtStore(graph);
        String before = store.current().getFirst().version();
        writeEngine(ENGINE, 1);
        GtfsTestFixtures.dataService(tempDir.resolve("reload"), graph, "alpha", "beta").loadFromFiles();
        store.buildServed();

        BrowserDataPacked packed = manifest(store, graph).current().orElseThrow().getRegions().getFirst().getPacked();

        assertThat(packed.getUpdates()).extracting(BrowserDataUpdate::getFrom).containsExactly(before);
        String path = packed.getUpdates().getFirst().getPath();
        assertThat(path).matches("/api/browser-data/[0-9a-f]{16}\\.update");
        assertThat(manifest(store, graph).updateFile(path.replaceAll(".*/|\\.update", ""))).isPresent();
    }

    @Test
    void aReplacedEngineGetsItsNewVersion() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "alpha", "beta");
        BrowserDataManifest manifest = manifest(builtStore(graph), graph);
        writeEngine(ENGINE, 1);
        manifest.current();

        writeEngine(NEW_ENGINE, 2);

        assertThat(manifest.current().orElseThrow().getEngineVersion()).isEqualTo(ContentVersion.of(NEW_ENGINE));
    }

    @Test
    void withoutABuiltEngineBrowsersSearchOnTheServer() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "alpha", "beta");
        BrowserDataStore store = builtStore(graph);

        assertThat(manifest(store, graph).current()).isEmpty();
    }

    private BrowserDataStore builtStore(TransitGraph graph) {
        BrowserDataStore store = GtfsTestFixtures.browserDataStore(tempDir, graph);
        store.buildServed();
        return store;
    }

    private BrowserDataManifest manifest(BrowserDataStore store, TransitGraph graph) {
        return new BrowserDataManifest(store, graph, new DefaultResourceLoader(),
                tempDir.toUri() + "frontend/");
    }

    private void writeEngine(byte[] content, long modifiedSeconds) throws IOException {
        Path engine = tempDir.resolve("frontend/engine/search.wasm");
        Files.createDirectories(engine.getParent());
        Files.write(engine, content);
        Files.setLastModifiedTime(engine, FileTime.fromMillis(modifiedSeconds * 1000));
    }
}
