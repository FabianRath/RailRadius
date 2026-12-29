package com.railradius.service;

import com.railradius.dto.FlaggedStation;
import com.railradius.dto.StationSanityReport;
import com.railradius.util.ContentVersion;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;

import static com.railradius.service.Eventually.awaitQuietly;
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
        server.setExecutor(Thread::startVirtualThread);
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

    // Without one of them every step of the refresh would fail at its start
    @Test
    void theRefreshListsEveryBeanThatItsBeansNeed() {
        List<Class<?>> beans = List.of(DataRefresh.BEANS);

        assertThat(beans.stream().flatMap(bean -> Stream.of(bean.getDeclaredConstructors()))
                .flatMap(constructor -> Stream.of(constructor.getParameterTypes()))
                .filter(type -> AnnotatedElementUtils.hasAnnotation(type, Component.class)))
                .isNotEmpty().isSubsetOf(beans);
    }

    @Test
    void versionTheServerStillHasIsNotDownloadedAgain() throws Exception {
        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);
        deployed();

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.NOTHING_NEW);
        assertThat(downloads).isEqualTo(1);
    }

    @Test
    void sameZipFromAServerWithoutValidatorsIsNothingNew() throws Exception {
        etag = null;
        refresh.updateFeeds(List.of(), TODAY);
        deployed();

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.NOTHING_NEW);
        assertThat(downloads).isEqualTo(2);
    }

    @Test
    void refusedVersionLeavesTheZipInUseAndIsReported() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        byte[] inUse = Files.readAllBytes(zip());
        lateVersion();

        refresh.updateFeeds(List.of(), TODAY.plusDays(1));

        assertThat(Files.readAllBytes(zip())).isEqualTo(inUse);
        assertThat(state().feed("zeta").problem()).contains("of the departures look moved by +60 min");
        refresh.check(TODAY.plusDays(4));
        assertThat(report()).contains("Refused", "take it anyway: refresh accept <feed>",
                "departures look moved by +60 min", "(for 3 days)");
    }

    // On the server the served store has no sanity report beside it
    @Test
    void aFlagOfTheReleasedStoreIsNotNewAlthoughTheServedStoreHasNoReport() throws Exception {
        FlaggedStation flag = FlaggedStation.builder().stopId("zeta:Z1").name("Zeta Hub").rule("speed").build();
        StationSanityReport report = StationSanityReport.builder().overrides(List.of()).unusedOverrides(List.of())
                .flagged(List.of(flag)).removed(List.of()).build();
        // As the build step leaves it, and as the script keeps it at a release
        SanityReportFile.beside(tempDir.resolve("gtfs-store.bin")).save(report);
        SanityReportFile.beside(tempDir.resolve("released-store.bin")).save(report);

        refresh.check(TODAY);

        assertThat(report()).doesNotContain("New flags of the station check");
    }

    @Test
    void comparisonWithAProblemHoldsTheStoreAndSaysHowToReleaseIt() {
        StoreComparison comparison = new StoreComparison(List.of("3 of 10 stations are gone"), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        RefreshReport report = new RefreshReport(TODAY, "refresh", new RefreshState(Map.of()), List.of(), List.of(),
                comparison, List.of(), List.of(), List.of());

        assertThat(report.isHeld()).isTrue();
        assertThat(report.text()).contains("HELD, needs a look", "3 of 10 stations are gone",
                "Release it anyway: refresh release");
    }

    @Test
    void tripsTheBuildLeftOutAreReported() throws Exception {
        Files.createDirectories(tempDir.resolve("new"));
        Files.writeString(tempDir.resolve("new").resolve("left-out-trips.txt"),
                "zeta:1 from Here to There: 140 stops, at most 127\n");

        refresh.check(TODAY);

        assertThat(report()).contains("Trips left out, as the search can't take them: 1",
                "zeta:1 from Here to There: 140 stops, at most 127");
    }

    @Test
    void refusedVersionCanBeAcceptedByHand() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        lateVersion();
        refresh.updateFeeds(List.of(), TODAY);

        assertThat(refresh.run(List.of("accept", "zeta"), TODAY)).isEqualTo(DataRefresh.DONE);

        assertThat(Files.readAllBytes(zip())).isEqualTo(served);
        assertThat(state().feed("zeta").problem()).isNull();
    }

    @Test
    void versionPutBackStaysUntilThePublisherHasANewerOne() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        byte[] first = Files.readAllBytes(zip());
        newVersion(2);
        refresh.updateFeeds(List.of(), TODAY);
        assertThat(Files.readAllBytes(zip())).isEqualTo(served);

        refresh.run(List.of("back", "zeta"), TODAY);
        refresh.updateFeeds(List.of(), TODAY);
        assertThat(Files.readAllBytes(zip())).isEqualTo(first);

        newVersion(3);
        refresh.updateFeeds(List.of(), TODAY);
        assertThat(Files.readAllBytes(zip())).isEqualTo(served);
    }

    @Test
    void zipsThatAreNotServedAreSomethingNewWithoutADownload() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);

        // Not deployed yet, or undone
        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);
        deployed();
        newVersion(2);
        refresh.updateFeeds(List.of(), TODAY);
        deployed();
        refresh.run(List.of("back", "zeta"), TODAY);

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);
    }

    @Test
    void versionOfTheServedStoreCanBePutBackAfterSeveralNewOnes() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        deployed();
        byte[] inTheServedStore = Files.readAllBytes(zip());
        for (int version = 2; version <= 3; version++) {
            newVersion(version);
            refresh.updateFeeds(List.of(), TODAY);
        }

        refresh.run(List.of("back", "zeta"), TODAY);

        assertThat(Files.readAllBytes(zip())).isEqualTo(inTheServedStore);
    }

    @Test
    void versionOfTheServedStoreIsKeptAlsoWhenAnotherZipHasChangedSince() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        deployed();
        newVersion(2);
        refresh.updateFeeds(List.of(), TODAY);
        deployed();
        byte[] inTheServedStore = Files.readAllBytes(zip());
        // Put in by hand, so the zips are not the served store's any more
        Files.write(gtfsDir.resolve("gtfs_vietnam.zip"), served);
        newVersion(3);
        refresh.updateFeeds(List.of(), TODAY.plusDays(7));

        refresh.run(List.of("back", "zeta"), TODAY.plusDays(7));

        assertThat(Files.readAllBytes(zip())).isEqualTo(inTheServedStore);
    }

    @Test
    void reportNamesTheVersionsSinceTheServedStoreWasBuiltAlsoOfTheSameDay() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        deployed();
        refresh.updateFeeds(List.of(), TODAY);
        assertThat(state().feed("zeta").changes()).isEmpty();
        newVersion(2);

        refresh.updateFeeds(List.of(), TODAY);
        refresh.updateFeeds(List.of(), TODAY);
        refresh.check(TODAY);

        assertThat(report()).contains("New versions in use: 1", "zeta: trains a day");
    }

    @Test
    void unreadableBuildInfoOfTheServedStoreLeadsToANewStore() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        deployed();
        Files.write(BuildInfo.fileOf(servedStore()), new byte[0]);

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);
    }

    @Test
    void stateThatCannotBeReadDoesNotStopTheNextRun() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        newVersion(2);
        refresh.updateFeeds(List.of(), TODAY);
        Path state = tempDir.resolve("state.json");
        assertThat(Files.readString(state)).contains("\"trainDaysBefore\"");
        // As a version writes it that doesn't have this number yet
        Files.writeString(state, Files.readString(state).replaceAll("(?m)^.*\"trainDaysBefore\".*\\R", ""));
        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);
        assertThat(state().feed("zeta").validators().etag()).isEqualTo(etag);

        Files.write(state, new byte[0]);
        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);
    }

    @Test
    void acceptThatWasCutOffDoesNotStopTheNextRun() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        lateVersion();
        refresh.updateFeeds(List.of(), TODAY);
        assertThat(state().feed("zeta").held()).isTrue();
        // The zip went into place, but the state was not written any more
        Files.move(tempDir.resolve("held").resolve("gtfs_zeta.zip"), zip(), StandardCopyOption.REPLACE_EXISTING);

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);

        assertThat(state().feed("zeta").problem()).isNull();
    }

    // A bundle's zips are its parts', so the one downloaded equals none of them
    @Test
    void anUnchangedBundleFromAServerWithoutValidatorsIsNoNewVersion() throws Exception {
        etag = null;
        ByteArrayOutputStream bundle = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bundle)) {
            zip.putNextEntry(new ZipEntry("1/google_transit.zip"));
            zip.write(served);
        }
        served = bundle.toByteArray();

        refresh.updateFeeds(List.of(), TODAY);
        refresh.updateFeeds(List.of(), TODAY);

        assertThat(state().feed("zeta").changes()).hasSize(1);
    }

    @Test
    void downloadThatStallsEndsAndLeavesTheOtherFeedsAlone() throws Exception {
        CountDownLatch testOver = new CountDownLatch(1);
        server.createContext("/stalls.zip", exchange -> {
            exchange.sendResponseHeaders(200, served.length);
            exchange.getResponseBody().write(served, 0, served.length / 2);
            exchange.getResponseBody().flush();
            awaitQuietly(testOver);
        });
        refresh = refresh("alpha;http://localhost:" + server.getAddress().getPort() + "/stalls.zip\n" + feedLine(),
                // Also the limit of the feed that doesn't stall, on a busy machine
                Duration.ofSeconds(5));

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);
        testOver.countDown();

        assertThat(state().feed("alpha").problem()).contains("not finished within 5 s");
        assertThat(zip()).exists();
    }

    @Test
    void reportOfARunWithNothingNewNamesTheFeedsThatFail() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        deployed();
        lateVersion();

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.NOTHING_NEW);

        assertThat(report()).contains("nothing new", "Refused", "departures look moved by +60 min");
    }

    @Test
    void feedOnHoldKeepsItsZipUntilTheHoldEnds() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        byte[] inUse = Files.readAllBytes(zip());
        refresh = refresh(feedLine() + "\nzeta;hold;" + TODAY.plusDays(1) + ";the new zip is the old timetable");
        newVersion(2);

        refresh.updateFeeds(List.of(), TODAY.plusDays(1));
        assertThat(Files.readAllBytes(zip())).isEqualTo(inUse);
        refresh.check(TODAY.plusDays(1));
        assertThat(report()).contains("On hold in the feed list", "the new zip is the old timetable");

        refresh.updateFeeds(List.of(), TODAY.plusDays(2));
        assertThat(Files.readAllBytes(zip())).isEqualTo(served);
    }

    @Test
    void neitherStateNorReportHoldsADownloadUrl() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        server.stop(0);
        refresh.updateFeeds(List.of(), TODAY);
        refresh.check(TODAY);

        assertThat(report()).contains("Not downloaded", "zeta: Download failed: ConnectException")
                .doesNotContain("localhost", "s3cret-key");
        assertThat(Files.readString(tempDir.resolve("state.json"))).doesNotContain("localhost", "s3cret-key");
        assertThat(FeedDownloader.withoutUrls("Invalid redirect https://a.example/k3y/x.zip?token=1 (302)"))
                .isEqualTo("Invalid redirect <url> (302)");
    }

    @Test
    void aRefusedVersionStaysHeldWhenTheNextUrlFails() throws Exception {
        server.createContext("/mirror.zip", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        refresh.updateFeeds(List.of(), TODAY);
        lateVersion();
        refresh = refresh(feedLine() + "\nzeta;http://localhost:" + server.getAddress().getPort() + "/mirror.zip");

        refresh.updateFeeds(List.of(), TODAY);

        assertThat(state().feed("zeta").held()).isTrue();
        assertThat(state().feed("zeta").problem()).contains("moved by +60 min", "HTTP 404");
    }

    @Test
    void networkOfThisMachineBeingDownIsAFailure() throws Exception {
        server.stop(0);

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.FAILED);
    }

    // The feed has one of the refresh's starts, Basel SBB, so both stores are searched
    @Test
    void checkOfAStoreWithARenamedStopSearchesBothAndMapsTheOldId() throws Exception {
        Path served = Files.createDirectories(tempDir.resolve("served"));
        GtfsTestFixtures.load(served, "switzerland");
        Path built = Files.createDirectories(tempDir.resolve("new"));
        GtfsTestFixtures.loadEdited(built, "switzerland", text -> text.replaceAll("\\b8799999\\b", "8799999N"));
        ReflectionTestUtils.setField(refresh, "servedStore", served.resolve("gtfs-store.bin"));
        ReflectionTestUtils.setField(refresh, "engineDirectory", "../engine/target/release");

        assertThat(refresh.check(TODAY)).isEqualTo(DataRefresh.DONE);

        assertThat(built.resolve("moved-stations.tsv")).content()
                .contains("switzerland:8799999\tswitzerland:8799999N");
        // Under its new ID the station is neither gone nor new, and as many are reached from the start
        assertThat(report()).contains("Stations reached with 2 changes: 1", "Swiss Start: 3 -> 3")
                .doesNotContain("Stations gone", "New stations");
    }

    // The served store already has the start under a new ID, which the build before noted beside it
    @Test
    void aStartThatWasRenamedBeforeTheServedStoreIsStillCompared() throws Exception {
        Path served = Files.createDirectories(tempDir.resolve("served"));
        GtfsTestFixtures.loadEdited(served, "switzerland", text -> text.replaceAll("\\b8500010\\b", "8500010N"));
        Files.writeString(served.resolve("moved-stations.tsv"),
                "switzerland:8500010\tswitzerland:8500010N\n");
        Path built = Files.createDirectories(tempDir.resolve("new"));
        GtfsTestFixtures.loadEdited(built, "switzerland", text -> text.replaceAll("\\b8500010\\b", "8500010N"));
        ReflectionTestUtils.setField(refresh, "servedStore", served.resolve("gtfs-store.bin"));
        ReflectionTestUtils.setField(refresh, "engineDirectory", "../engine/target/release");

        assertThat(refresh.check(TODAY)).isEqualTo(DataRefresh.DONE);

        assertThat(report()).contains("Stations reached with 2 changes: 1", "Swiss Start: 3 -> 3");
    }

    // state.json outlives the jar that wrote it
    @Test
    void stateWithNumbersThatAreNoLongerKeptIsStillRead() throws Exception {
        Path file = Files.writeString(tempDir.resolve("state.json"), """
                {"feeds": {"zeta": {"urlKey": "k", "held": false, "changes": [{"takenOver": "2026-02-01T00:00:00Z",
                "source": "zeta", "forced": false, "notes": [],
                "comparison": {"trainDaysAfter": 28, "lostAbroad": 2, "gainedStations": 3}}]}}}
                """);

        assertThat(RefreshState.read(file).feed("zeta").changes())
                .extracting(change -> change.comparison().trainsPerDayAfter())
                .containsExactly(1);
    }

    private void lateVersion() throws IOException {
        served = zeta(DataRefreshTest::anHourLate);
        etag = "\"v2\"";
    }

    private void newVersion(int number) throws IOException {
        served = zeta(text -> text.replace("Zeta Hub", "Zeta Hub " + number));
        etag = "\"v" + number + "\"";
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
        return refresh(feedLine, Duration.ofMinutes(1));
    }

    private DataRefresh refresh(String feedLine, Duration downloadTimeout) throws IOException {
        Path feedList = Files.writeString(tempDir.resolve("gtfs-feeds.txt"), feedLine);
        gtfsDir = tempDir.resolve("gtfs");
        FeedDownloader downloader = new FeedDownloader(new MockEnvironment(), GtfsTestFixtures.feedGate());
        ReflectionTestUtils.setField(downloader, "downloadTimeout", downloadTimeout);
        DataRefresh created = new DataRefresh(new FeedRegistry(feedList.toString()), downloader, null,
                GtfsTestFixtures.stationSanity(tempDir), new GtfsDirectory(gtfsDir.toString()));
        ReflectionTestUtils.setField(created, "directory", tempDir);
        ReflectionTestUtils.setField(created, "scriptName", "refresh");
        ReflectionTestUtils.setField(created, "storeFile", tempDir.resolve("new").resolve("gtfs-store.bin"));
        ReflectionTestUtils.setField(created, "servedStore", servedStore());
        return created;
    }

    /** The served store is the one built from the zips in use now. */
    private void deployed() throws IOException {
        List<Path> zips = List.of(zip());
        BuildInfo.write(servedStore(), ContentVersion.sha256(zips), zips);
    }

    private Path servedStore() {
        return tempDir.resolve("served.bin");
    }

    private Path zip() {
        return gtfsDir.resolve("gtfs_zeta.zip");
    }

    private RefreshState state() {
        return RefreshState.read(tempDir.resolve("state.json"));
    }

    private String report() throws IOException {
        return Files.readString(tempDir.resolve("report.txt"));
    }

    private byte[] zeta(UnaryOperator<String> edit) throws IOException {
        return Files.readAllBytes(GtfsTestFixtures.editedZip(tempDir, "zeta", (name, text) -> edit.apply(text)));
    }
}
