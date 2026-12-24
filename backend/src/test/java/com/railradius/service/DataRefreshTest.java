package com.railradius.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

class DataRefreshTest {

    // zeta's services run from 2026-01-05 to 2026-03-29
    private static final LocalDate TODAY = LocalDate.of(2026, 2, 9);
    private static final String ETAG = "\"v1\"";
    private static final String SECRET_PATH = "/download/s3cret-key/zeta.zip";

    @TempDir
    Path tempDir;

    private Path gtfsDir;
    private DataRefresh refresh;
    private HttpServer server;
    private byte[] served;
    private String etag = ETAG;
    private int downloads;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            boolean known = etag != null && etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
            if (etag != null) exchange.getResponseHeaders().add("ETag", etag);
            if (known) {
                exchange.sendResponseHeaders(304, -1);
            } else {
                downloads++;
                exchange.sendResponseHeaders(200, served.length);
                exchange.getResponseBody().write(served);
            }
            exchange.close();
        });
        server.start();
        refresh = refresh(feedLine());
        served = zeta(UnaryOperator.identity());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void versionTheServerStillHasIsNotDownloadedAgain() throws Exception {
        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);
        released();

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.NOTHING_NEW);
        assertThat(downloads).isEqualTo(1);
    }

    @Test
    void sameZipFromAServerWithoutValidatorsIsNothingNew() throws Exception {
        etag = null;
        refresh.updateFeeds(List.of(), TODAY);
        released();

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.NOTHING_NEW);
        assertThat(downloads).isEqualTo(2);
    }

    @Test
    void refusedVersionLeavesTheZipInUseAndIsReported() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        byte[] inUse = Files.readAllBytes(zip());
        served = zeta(DataRefreshTest::anHourLate);
        etag = "\"v2\"";

        refresh.updateFeeds(List.of(), TODAY.plusDays(1));

        assertThat(Files.readAllBytes(zip())).isEqualTo(inUse);
        assertThat(state().feed("zeta").problem()).contains("of the departures look moved by +60 min");
        refresh.check(tempDir.resolve("none.bin"), TODAY.plusDays(4));
        assertThat(report()).contains("Refused", "departures look moved by +60 min", "(for 3 days)");
    }

    @Test
    void refusedVersionCanBeAcceptedByHand() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        served = zeta(DataRefreshTest::anHourLate);
        etag = "\"v2\"";
        refresh.updateFeeds(List.of(), TODAY);

        assertThat(refresh.run(List.of("accept", "zeta"), TODAY)).isEqualTo(DataRefresh.DONE);

        assertThat(Files.readAllBytes(zip())).isEqualTo(served);
        assertThat(state().feed("zeta").problem()).isNull();
    }

    @Test
    void versionPutBackStaysUntilThePublisherHasANewerOne() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        byte[] first = Files.readAllBytes(zip());
        served = zeta(text -> text.replace("Zeta Hub", "Zeta Hub 2"));
        etag = "\"v2\"";
        refresh.updateFeeds(List.of(), TODAY);
        assertThat(Files.readAllBytes(zip())).isEqualTo(served);

        refresh.run(List.of("back", "zeta"), TODAY);
        refresh.updateFeeds(List.of(), TODAY);
        assertThat(Files.readAllBytes(zip())).isEqualTo(first);

        served = zeta(text -> text.replace("Zeta Hub", "Zeta Hub 3"));
        etag = "\"v3\"";
        refresh.updateFeeds(List.of(), TODAY);
        assertThat(Files.readAllBytes(zip())).isEqualTo(served);
    }

    @Test
    void feedOnHoldKeepsItsZipUntilTheHoldEnds() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        byte[] inUse = Files.readAllBytes(zip());
        refresh = refresh(feedLine() + "\nzeta;hold;" + TODAY.plusDays(1) + ";the new zip is the old timetable");
        served = zeta(text -> text.replace("Zeta Hub", "Zeta Hub 2"));
        etag = "\"v2\"";

        refresh.updateFeeds(List.of(), TODAY.plusDays(1));
        assertThat(Files.readAllBytes(zip())).isEqualTo(inUse);
        refresh.check(tempDir.resolve("none.bin"), TODAY.plusDays(1));
        assertThat(report()).contains("On hold in the feed list", "the new zip is the old timetable");

        refresh.updateFeeds(List.of(), TODAY.plusDays(2));
        assertThat(Files.readAllBytes(zip())).isEqualTo(served);
    }

    @Test
    void neitherStateNorReportHoldsADownloadUrl() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        server.stop(0);
        refresh.updateFeeds(List.of(), TODAY);
        refresh.check(tempDir.resolve("none.bin"), TODAY);

        assertThat(report()).contains("Not downloaded", "zeta: Download failed: ConnectException")
                .doesNotContain("localhost", "s3cret-key");
        assertThat(Files.readString(tempDir.resolve("state.json"))).doesNotContain("localhost", "s3cret-key");
        assertThat(FeedDownloader.withoutUrls("Invalid redirect https://a.example/k3y/x.zip?token=1 (302)"))
                .isEqualTo("Invalid redirect <url> (302)");
    }

    @Test
    void networkOfThisMachineBeingDownIsAFailure() throws Exception {
        server.stop(0);

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.FAILED);
    }

    private static String anHourLate(String text) {
        String moved = text;
        for (int hour = 23; hour >= 0; hour--) {
            moved = moved.replace(String.format(",%02d:", hour), String.format(",%02d:", hour + 1));
        }
        return moved;
    }

    private String feedLine() {
        return "zeta;http://localhost:" + server.getAddress().getPort() + SECRET_PATH;
    }

    private DataRefresh refresh(String feedLine) throws IOException {
        Path feedList = Files.writeString(tempDir.resolve("gtfs-feeds.txt"), feedLine);
        gtfsDir = tempDir.resolve("gtfs");
        FeedGate gate = new FeedGate(new ThinningCheck(0.35), GtfsTestFixtures.countryLocator());
        DataRefresh created = new DataRefresh(new FeedRegistry(feedList.toString()),
                new FeedDownloader(new MockEnvironment(), gate), null, GtfsTestFixtures.stationSanity(tempDir),
                new GtfsDirectory(gtfsDir.toString()));
        ReflectionTestUtils.setField(created, "directory", tempDir);
        ReflectionTestUtils.setField(created, "storeFile", tempDir.resolve("new").resolve("gtfs-store.bin"));
        return created;
    }

    private void released() throws Exception {
        refresh.run(List.of("released"), TODAY);
    }

    private Path zip() {
        return gtfsDir.resolve("gtfs_zeta.zip");
    }

    private RefreshState state() throws IOException {
        return RefreshState.read(tempDir.resolve("state.json"));
    }

    private String report() throws IOException {
        return Files.readString(tempDir.resolve("report.txt"));
    }

    private byte[] zeta(UnaryOperator<String> edit) throws IOException {
        Path folder = Files.createTempDirectory(tempDir, "zeta");
        try (var files = Files.list(GtfsTestFixtures.resource("gtfs-mini/zeta"))) {
            for (Path file : files.toList()) {
                Files.writeString(folder.resolve(file.getFileName().toString()), edit.apply(Files.readString(file)));
            }
        }
        Path zip = Files.createTempFile(tempDir, "served", ".zip");
        GtfsTestFixtures.zipFolder(folder, zip);
        return Files.readAllBytes(zip);
    }
}
