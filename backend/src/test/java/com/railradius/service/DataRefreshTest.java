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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataRefreshTest {

    // zeta's services run from 2026-01-05 to 2026-03-29
    private static final LocalDate TODAY = LocalDate.of(2026, 2, 9);
    private static final String ETAG = "\"v1\"";
    private static final String SECRET_PATH = "/download/s3cret-key/zeta.zip";
    // Within the download timeout, so that what never comes fails the assertion and not the download
    private static final Duration IN_TIME = Duration.ofSeconds(20);

    @TempDir
    Path tempDir;

    private Path gtfsDir;
    private DataRefresh refresh;
    private HttpServer server;
    private byte[] served;
    private String etag = ETAG;
    private int downloads;
    // Further publishers, each a server of its own by its port
    private final List<HttpServer> publishers = new ArrayList<>();
    private final Set<HttpServer> askedTwiceAtOnce = ConcurrentHashMap.newKeySet();
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final AtomicInteger downloadsNow = new AtomicInteger();
    private final AtomicInteger mostDownloadsAtOnce = new AtomicInteger();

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
        publishers.forEach(publisher -> publisher.stop(0));
    }

    // Without one of them every step of the refresh would fail at its start
    @Test
    void theRefreshListsEveryBeanThatItsBeansNeed() {
        List<Class<?>> beans = List.of(DataRefresh.BEANS);

        assertThat(beans.stream().flatMap(bean -> Stream.of(bean.getDeclaredConstructors()))
                .flatMap(constructor -> Stream.of(constructor.getParameterTypes()))
                .filter(type -> AnnotatedElementUtils.hasAnnotation(type, Component.class)))
                .isNotEmpty().isSubsetOf(beans);
        // The server parses every feed every time: little to gain there, and a stale feed would go live unseen
        assertThat(beans).doesNotContain(ParsedFeedCache.class);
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
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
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
            await(testOver, Duration.ofMinutes(1));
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

    // In the tests' cities.txt one of Ghosttown's two stations is served; Cityham's Harbour has a new ID in this store
    @Test
    void stationsOfACityThatAreGoneAreReportedButNotRenamedOnes() throws Exception {
        Path served = Files.createDirectories(tempDir.resolve("served"));
        GtfsTestFixtures.load(served, "cityham");
        Path built = Files.createDirectories(tempDir.resolve("new"));
        GtfsTestFixtures.loadEdited(built, "cityham", text -> text.replaceAll("\\bC3\\b", "C3N"));
        ReflectionTestUtils.setField(refresh, "servedStore", served.resolve("gtfs-store.bin"));
        ReflectionTestUtils.setField(refresh, "engineDirectory", "../engine/target/release");

        refresh.check(TODAY);

        assertThat(report()).contains("Ghosttown: cityham:GONE").doesNotContain("Cityham: ");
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

    @Test
    void aServedStoreThatCannotBeReadHoldsTheNewOne() throws Exception {
        Files.writeString(servedStore(), "a store of the format before");

        assertThat(refresh.check(TODAY)).isEqualTo(DataRefresh.HELD);

        assertThat(report()).contains("HELD", "not compared");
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

    @Test
    void severalServersAreAskedAtOnceButEachForOneZipAtATime() throws Exception {
        CountDownLatch otherAsked = new CountDownLatch(1);
        AtomicBoolean whileTheFirstWasSending = new AtomicBoolean();
        HttpServer first = publisher(path -> {
            if (path.equals("/a1.zip")) whileTheFirstWasSending.set(await(otherAsked, IN_TIME));
            pause();
        });
        HttpServer second = publisher(path -> otherAsked.countDown());
        // c falls back to the first server, which is asked for its own feeds then
        refresh = refresh(String.join("\n", line("a1", first), line("a2", first), line("b", second),
                line("c", second, "/gone.zip"), line("c", first)));

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);

        assertThat(whileTheFirstWasSending).isTrue();
        assertThat(askedTwiceAtOnce).isEmpty();
        assertThat(asked).contains("/c.zip");
        assertThat(state().feeds().values()).allMatch(feed -> feed.problem() == null && !feed.changes().isEmpty());
    }

    @Test
    void theServerWithTheMostToDownloadComesFirstAndFourAreAskedAtOnce() throws Exception {
        CountDownLatch fourAsked = new CountDownLatch(4);
        StringBuilder feeds = new StringBuilder();
        Files.createDirectories(tempDir.resolve("gtfs"));
        // s1 has the smallest zip in use and s5 the largest
        for (int size = 1; size <= 5; size++) {
            HttpServer publisher = publisher(path -> {
                fourAsked.countDown();
                await(fourAsked, IN_TIME);
                pause();
            });
            feeds.append(line("s" + size, publisher)).append('\n');
            Files.write(tempDir.resolve("gtfs").resolve("gtfs_s" + size + ".zip"), new byte[size]);
        }
        refresh = refresh(feeds.toString());

        refresh.updateFeeds(List.of(), TODAY);

        assertThat(asked).hasSize(5).last().isEqualTo("/s1.zip");
        assertThat(mostDownloadsAtOnce).hasValue(4);
    }

    @Test
    void slowAndFailingFeedsLeaveTheOthersAloneAndTheStateInTheListsOrder() throws Exception {
        refresh.updateFeeds(List.of(), TODAY);
        CountDownLatch othersDone = new CountDownLatch(1);
        HttpServer slow = publisher(path -> await(othersDone, IN_TIME));
        HttpServer fast = publisher(path -> {
            if (path.equals("/gamma.zip")) othersDone.countDown();
        });
        refresh = refresh(String.join("\n", feedLine(), line("alpha", slow), line("beta", fast, "/gone.zip"),
                "delta;http://[unreadable", line("gamma", fast)));

        assertThat(refresh.updateFeeds(List.of(), TODAY)).isEqualTo(DataRefresh.DONE);

        // zeta was in the file, the others follow as listed, although alpha was the last to be done
        assertThat(state().feeds().keySet()).containsExactly("zeta", "alpha", "beta", "delta", "gamma");
        assertThat(state().feed("alpha").changes()).hasSize(1);
        assertThat(state().feed("beta").problem()).isEqualTo("HTTP 404");
        assertThat(state().feed("delta").problem()).startsWith("Download failed: IllegalArgumentException");
        assertThat(state().feed("gamma").changes()).hasSize(1);
        assertThat(zip("alpha")).exists();
        assertThat(zip("gamma")).exists();
    }

    @Test
    void stateThatCannotBeWrittenEndsTheRunWithoutFurtherDownloads() throws Exception {
        Files.createDirectories(tempDir.resolve("state.json.part").resolve("in the way"));
        HttpServer publisher = publisher(path -> { });
        refresh = refresh(line("a1", publisher) + "\n" + line("a2", publisher));

        assertThatThrownBy(() -> refresh.updateFeeds(List.of(), TODAY)).isInstanceOf(IOException.class);

        assertThat(asked).containsExactly("/a1.zip");
    }

    private void lateVersion() throws IOException {
        served = zeta(DataRefreshTest::anHourLate);
        etag = "\"v2\"";
    }

    /** Sends the zip of {@link #served}, after what {@code before} does with the path asked for; 404 for gone.zip. */
    private HttpServer publisher(Consumer<String> before) throws IOException {
        HttpServer publisher = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        publisher.setExecutor(Thread::startVirtualThread);
        AtomicInteger here = new AtomicInteger();
        publisher.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/gone.zip")) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            asked.add(path);
            if (here.incrementAndGet() > 1) askedTwiceAtOnce.add(publisher);
            mostDownloadsAtOnce.accumulateAndGet(downloadsNow.incrementAndGet(), Math::max);
            before.accept(path);
            // Before the answer, as the next request may come as soon as it is sent
            here.decrementAndGet();
            downloadsNow.decrementAndGet();
            exchange.sendResponseHeaders(200, served.length);
            exchange.getResponseBody().write(served);
            exchange.close();
        });
        publisher.start();
        publishers.add(publisher);
        return publisher;
    }

    private static String line(String source, HttpServer publisher) {
        return line(source, publisher, "/" + source + ".zip");
    }

    private static String line(String source, HttpServer publisher, String path) {
        return source + ";http://localhost:" + publisher.getAddress().getPort() + path;
    }

    /** False if the time was up first. */
    private static boolean await(CountDownLatch latch, Duration atMost) {
        try {
            return latch.await(atMost.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // Long enough that a second request to the same server would arrive during the first
    private static void pause() {
        await(new CountDownLatch(1), Duration.ofMillis(200));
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
        GtfsDirectory gtfsDirectory = new GtfsDirectory(gtfsDir.toString());
        RefreshDownloads refreshDownloads =
                new RefreshDownloads(downloader, gtfsDirectory, RefreshDownloads.feedDownloadExecutor());
        ReflectionTestUtils.setField(refreshDownloads, "directory", tempDir);
        ReflectionTestUtils.setField(refreshDownloads, "servedStore", servedStore());
        DataRefresh created = new DataRefresh(new FeedRegistry(feedList.toString()), refreshDownloads, null,
                GtfsTestFixtures.stationSanity(tempDir), gtfsDirectory);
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
        return zip("zeta");
    }

    private Path zip(String source) {
        return gtfsDir.resolve("gtfs_" + source + ".zip");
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
