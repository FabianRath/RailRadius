package com.railradius.service;

import com.railradius.dto.FeedDownloadResult;
import com.railradius.dto.FeedDownloadResult.Outcome;
import com.railradius.dto.FeedStatus;
import com.railradius.dto.FeedStatus.State;
import com.railradius.dto.FeedStorage;
import com.railradius.dto.OperatorEnd;
import com.railradius.service.FeedRegistry.FeedHold;
import com.railradius.service.FeedRegistry.FeedSource;
import com.railradius.service.FeedRegistry.FeedUrl;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class FeedUpdateCenterTest {

    // zeta's services run from 2026-01-05 to 2026-03-29
    private static final LocalDate ZETA_FIRST_DAY = LocalDate.of(2026, 1, 5);
    private static final LocalDate ZETA_LAST_DAY = LocalDate.of(2026, 3, 29);
    private static final LocalDate DURING_ZETA = LocalDate.of(2026, 3, 8);
    private static final LocalDate AFTER_ZETA = LocalDate.of(2026, 10, 5);
    private static final LocalDate LATER_ZETA_LAST_DAY = LocalDate.of(2027, 3, 29);
    private static final int EXPIRING_DAYS = 30;
    private static final double THINNED_OUT_SHARE = 0.35;
    private static final String EARLY_OPERATOR = "Early Rail";
    private static final String FEED_PATH = "/feed.zip";
    private static final String MIRROR_PATH = "/mirror.zip";
    private static final int HTTP_OK = 200;
    private static final int HTTP_NOT_FOUND = 404;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final String AUTH_SETTING = "railradius.feeds.auth.zeta";
    private static final String AUTH_HEADER = "Basic ${" + AUTH_SETTING + "}";
    // Random bytes don't compress, so the padded zip is several times the size of plain zeta
    private static final int PADDING_BYTES = 200_000;

    @TempDir
    Path tempDir;

    private Path gtfsDir;
    private GtfsLoadProgress loadProgress;
    private MockEnvironment environment;
    private FeedUpdateCenter center;
    private HttpServer server;
    private final MeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void setUp() throws IOException {
        gtfsDir = Files.createDirectories(tempDir.resolve("gtfs"));
        loadProgress = new GtfsLoadProgress();
        environment = new MockEnvironment();
        Path feedList = Files.writeString(tempDir.resolve("gtfs-feeds.txt"), """
                austria;https://example.org/at.zip
                germany;https://example.org/de.zip
                greece;https://example.org/gr.zip
                greece;hold;2026-12-31;Fewer trains
                """);
        ThinningCheck thinningCheck = new ThinningCheck(THINNED_OUT_SHARE);
        FeedGate gate = new FeedGate(thinningCheck, GtfsTestFixtures.countryLocator());
        center = new FeedUpdateCenter(new FeedRegistry(feedList.toString()),
                new FeedDownloader(environment, gate), thinningCheck, loadProgress,
                new GtfsDirectory(gtfsDir.toString()), meters);
        ReflectionTestUtils.setField(center, "expiringDays", EXPIRING_DAYS);
        expectSources("zeta");
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void feedPastItsLastServiceDayIsExpired() throws IOException {
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));

        FeedStatus status = center.statuses(AFTER_ZETA).getFirst();

        assertThat(status.getSource()).isEqualTo("zeta");
        assertThat(status.getState()).isEqualTo(State.EXPIRED);
        assertThat(status.getFirstServiceDate()).isEqualTo(ZETA_FIRST_DAY);
        assertThat(status.getLastServiceDate()).isEqualTo(ZETA_LAST_DAY);
        assertThat(status.getDaysLeft()).isNegative();
    }

    @Test
    void feedEndingWithinTheWarningWindowIsExpiring() throws IOException {
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));

        FeedStatus status = center.statuses(DURING_ZETA).getFirst();

        assertThat(status.getState()).isEqualTo(State.EXPIRING);
        assertThat(status.getDaysLeft()).isEqualTo(21);
    }

    @Test
    void mainOperatorStoppingLongBeforeTheCalendarEndsMakesTheFeedExpiring() throws IOException {
        zipZetaWithSecondOperator(gtfsDir.resolve("gtfs_zeta.zip"), "20260320");

        FeedStatus status = center.statuses(DURING_ZETA).getFirst();

        assertThat(status.getState()).isEqualTo(State.EXPIRING);
        assertThat(status.getLastServiceDate()).isEqualTo(LATER_ZETA_LAST_DAY);
        assertThat(status.getEarlyEndingOperators())
                .extracting(OperatorEnd::getOperator, OperatorEnd::getLastServiceDate)
                .containsExactly(tuple(EARLY_OPERATOR, LocalDate.of(2026, 3, 20)));
    }

    @Test
    void mainOperatorStoppingEarlyButAfterTheWarningWindowLeavesTheFeedOk() throws IOException {
        zipZetaWithSecondOperator(gtfsDir.resolve("gtfs_zeta.zip"), "20261220");

        FeedStatus status = center.statuses(DURING_ZETA).getFirst();

        assertThat(status.getState()).isEqualTo(State.OK);
        assertThat(status.getEarlyEndingOperators()).extracting(OperatorEnd::getOperator)
                .containsExactly(EARLY_OPERATOR);
    }

    @Test
    void feedEndingAfterTheWarningWindowIsOk() throws IOException {
        zipZetaEndingIn2027(gtfsDir.resolve("gtfs_zeta.zip"));

        assertThat(center.statuses(DURING_ZETA).getFirst().getState()).isEqualTo(State.OK);
    }

    @Test
    void feedWithOneLeftoverDateFarAheadHasThinnedOut() throws IOException {
        Path folder = zetaFolder(text -> text.replace("20260329", "20260301"));
        appendLine(folder.resolve("calendar_dates.txt"), "ALL,20270329,1");
        GtfsTestFixtures.zipFolder(folder, gtfsDir.resolve("gtfs_zeta.zip"));

        FeedStatus status = center.statuses(DURING_ZETA).getFirst();

        assertThat(status.getState()).isEqualTo(State.THINNED_OUT);
        assertThat(status.getLastServiceDate()).isEqualTo(LATER_ZETA_LAST_DAY);
        assertThat(status.getTrainsPerDay().getBusiestWeek()).isEqualTo(6);
        assertThat(status.getTrainsPerDay().getNextWeeks()).containsExactly(0, 0, 0, 0);
    }

    @Test
    void feedWithOnlyAFewTrainsLeftHasThinnedOut() throws IOException {
        zipThinnedOutZeta(gtfsDir.resolve("gtfs_zeta.zip"));

        FeedStatus status = center.statuses(DURING_ZETA).getFirst();

        assertThat(status.getState()).isEqualTo(State.THINNED_OUT);
        assertThat(status.getEarlyEndingOperators()).isEmpty();
        assertThat(status.getTrainsPerDay().getNextWeeks()).containsExactly(1, 1, 1, 1);
    }

    @Test
    void feedWhoseBusesRunOnAfterItsTrainsHasThinnedOut() throws IOException {
        Path folder = zetaFolder(text -> text.replace("20260329", "20260301"));
        appendLine(folder.resolve("routes.txt"), "BR,B1,Zeta Bus,3");
        appendLine(folder.resolve("trips.txt"), "BR,BUS,BT1");
        appendLine(folder.resolve("calendar.txt"), "BUS,1,1,1,1,1,1,1,20260105,20270329");
        GtfsTestFixtures.zipFolder(folder, gtfsDir.resolve("gtfs_zeta.zip"));

        assertThat(center.statuses(DURING_ZETA).getFirst().getState()).isEqualTo(State.THINNED_OUT);
    }

    @Test
    void aQuietHolidayWeekLeavesTheFeedOk() throws IOException {
        Path folder = zetaFolder(text -> text.replace("20260329", "20270329"));
        // No weekday trains from Tuesday to Friday, which leaves about 60 % of the week's trains
        for (String day : List.of("20260310", "20260311", "20260312", "20260313")) {
            appendLine(folder.resolve("calendar_dates.txt"), "WD," + day + ",2");
        }
        GtfsTestFixtures.zipFolder(folder, gtfsDir.resolve("gtfs_zeta.zip"));

        assertThat(center.statuses(DURING_ZETA).getFirst().getState()).isEqualTo(State.OK);
    }

    @Test
    void fullerDownloadThatEndsEarlierReplacesAThinnedOutZip() throws IOException {
        zipThinnedOutZeta(gtfsDir.resolve("gtfs_zeta.zip"));
        Path served = tempDir.resolve("full.zip");
        GtfsTestFixtures.zipFeed("zeta", served);
        serve(HTTP_OK, Files.readAllBytes(served), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
        assertThat(result.getBefore().getState()).isEqualTo(State.THINNED_OUT);
        assertThat(result.getAfter().getLastServiceDate()).isEqualTo(ZETA_LAST_DAY);
    }

    @Test
    void thinnedOutDownloadIsRejectedThoughItEndsLater() throws IOException {
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));
        serve(HTTP_OK, Files.readAllBytes(zipThinnedOutZeta(tempDir.resolve("thin.zip"))), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).contains("only 1 trains a day");
    }

    @Test
    void thinnedOutDownloadReplacesAnExpiredZip() throws IOException {
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));
        serve(HTTP_OK, Files.readAllBytes(zipThinnedOutZeta(tempDir.resolve("thin.zip"))), false);

        assertThat(center.download(feed(), ZETA_LAST_DAY.plusDays(1)).getOutcome()).isEqualTo(Outcome.REPLACED);
    }

    @Test
    void feedBeforeItsFirstServiceDayIsNotYetValid() throws IOException {
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));

        assertThat(center.statuses(ZETA_FIRST_DAY.minusDays(1)).getFirst().getState())
                .isEqualTo(State.NOT_YET_VALID);
    }

    @Test
    void feedWithoutCalendarHasNoServiceDays() throws IOException {
        expectSources("alpha");
        GtfsTestFixtures.zipFeed("alpha", gtfsDir.resolve("gtfs_alpha.zip"));

        FeedStatus status = center.statuses(AFTER_ZETA).getFirst();

        assertThat(status.getState()).isEqualTo(State.NO_CALENDAR);
        assertThat(status.getLastServiceDate()).isNull();
        assertThat(status.getDaysLeft()).isNull();
    }

    @Test
    void fileThatIsNoZipIsUnreadable() throws IOException {
        expectSources("broken");
        Files.writeString(gtfsDir.resolve("gtfs_broken.zip"), "not a zip");

        assertThat(center.statuses(AFTER_ZETA).getFirst().getState()).isEqualTo(State.UNREADABLE);
    }

    @Test
    void feedMissingFromTheRegistryHasNoDownloadUrl() throws IOException {
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));

        assertThat(center.statuses(AFTER_ZETA).getFirst().getDownloadUrl()).isNull();
    }

    @Test
    void feedsAreSortedByStateThenByDaysLeft() throws IOException {
        expectSources("a", "missing");
        zipZeta(gtfsDir.resolve("gtfs_a.zip"), text -> text.replace("20260329", "20270329"));
        zipZeta(gtfsDir.resolve("gtfs_b.zip"), text -> text.replace("20260329", "20260920"));
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_c.zip"));
        zipZeta(gtfsDir.resolve("gtfs_d.zip"), text -> text.replace("20260329", "20261020"));
        GtfsTestFixtures.zipFeed("alpha", gtfsDir.resolve("gtfs_e.zip"));
        Files.writeString(gtfsDir.resolve("gtfs_f.zip"), "not a zip");
        GtfsTestFixtures.zipFeed("alpha", gtfsDir.resolve("gtfs_g.zip"));
        zipZeta(gtfsDir.resolve("gtfs_h.zip"),
                text -> text.replace("2026", "2027"));

        assertThat(center.statuses(AFTER_ZETA)).extracting(FeedStatus::getSource)
                .containsExactly("missing", "c", "b", "h", "e", "g", "f", "d", "a");
    }

    @Test
    void expectedFeedWithoutZipIsMissingAndDownloadable() throws IOException {
        expectSources("zeta", "austria");
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));

        FeedStatus missing = center.statuses(DURING_ZETA).getFirst();

        assertThat(missing.getSource()).isEqualTo("austria");
        assertThat(missing.getState()).isEqualTo(State.MISSING);
        assertThat(missing.getFileName()).isEqualTo("gtfs_austria.zip");
        assertThat(missing.getDownloadUrl()).isNotNull();
        assertThat(center.statuses(DURING_ZETA)).hasSize(2);
    }

    @Test
    void withoutConfiguredSourcesEveryRegisteredFeedIsExpected() {
        expectSources();

        assertThat(center.statuses(DURING_ZETA)).extracting(FeedStatus::getSource).contains("austria", "germany");
        assertThat(center.statuses(DURING_ZETA)).extracting(FeedStatus::getState).containsOnly(State.MISSING);
    }

    @Test
    void downloadCreatesAMissingGtfsDirectory() throws IOException {
        Path freshDir = tempDir.resolve("fresh-checkout").resolve("gtfs");
        ReflectionTestUtils.setField(center, "gtfsDirectory", new GtfsDirectory(freshDir.toString()));
        serve(HTTP_OK, Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
        assertThat(freshDir.resolve("gtfs_zeta.zip")).exists();
    }

    @Test
    void downloadReplacesTheFeedAndKeepsThePreviousZip() throws IOException {
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));
        serve(HTTP_OK, Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
        assertThat(result.getMessage()).startsWith("Downloaded from localhost:");
        assertThat(result.getBefore().getLastServiceDate()).isEqualTo(ZETA_LAST_DAY);
        assertThat(result.getAfter().getLastServiceDate()).isEqualTo(LATER_ZETA_LAST_DAY);
        assertThat(center.statuses(DURING_ZETA).getFirst().getLastServiceDate()).isEqualTo(LATER_ZETA_LAST_DAY);
        assertThat(gtfsDir.resolve(FeedDownloader.PREVIOUS_DIRECTORY).resolve("gtfs_zeta.zip")).exists();
        assertNoPartFileLeft();
    }

    @Test
    void feedOnHoldKeepsItsZipUntilTheHoldEnds() throws IOException {
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));
        serve(HTTP_OK, Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), false);
        FeedSource held = new FeedSource("zeta", feed().urls(), new FeedHold(DURING_ZETA, "Old timetable"));

        FeedDownloadResult refused = center.download(held, DURING_ZETA);

        assertThat(refused.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(refused.getMessage()).contains("2026-03-08", "Old timetable");
        assertThat(center.statuses(DURING_ZETA).getFirst().getLastServiceDate()).isEqualTo(ZETA_LAST_DAY);
        assertThat(center.download(held, DURING_ZETA.plusDays(1)).getOutcome()).isEqualTo(Outcome.REPLACED);
    }

    @Test
    void statusNamesTheHoldWhileItLasts() {
        expectSources("greece");
        LocalDate lastDay = LocalDate.of(2026, 12, 31);

        FeedStatus held = center.statuses(lastDay).getFirst();

        assertThat(held.getHeldUntil()).isEqualTo(lastDay);
        assertThat(held.getHoldReason()).isEqualTo("Fewer trains");
        assertThat(center.statuses(lastDay.plusDays(1)).getFirst().getHeldUntil()).isNull();
    }

    // B35
    @Test
    void downloadWithItsFilesInAFolderIsAccepted() throws IOException {
        Path served = tempDir.resolve("in-folder.zip");
        GtfsTestFixtures.zipFeedInFolder("zeta", served, "zeta_feed");
        serve(HTTP_OK, Files.readAllBytes(served), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
        assertThat(result.getAfter().getLastServiceDate()).isEqualTo(ZETA_LAST_DAY);
    }

    @Test
    void bundleOfGtfsZipsIsUnpackedIntoItsRailPartsAndReplacesThePlainZip() throws IOException {
        expectSources("zeta");
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));
        Path bundle = zipBundle(Map.of(
                "1/google_transit.zip", zipZetaEndingIn2027(tempDir.resolve("rail.zip")),
                "2/google_transit.zip", zipZeta(tempDir.resolve("metro.zip"),
                        text -> text.replace("20260329", "20270329").replace("Zeta Regional,2", "Zeta Regional,400")),
                "4/google_transit.zip", zipZeta(tempDir.resolve("bus.zip"),
                        text -> text.replace("20260329", "20270329").replace("Zeta Regional,2", "Zeta Regional,3"))));
        serve(HTTP_OK, Files.readAllBytes(bundle), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
        assertThat(result.getBefore().getLastServiceDate()).isEqualTo(ZETA_LAST_DAY);
        assertThat(result.getAfter().getLastServiceDate()).isEqualTo(LATER_ZETA_LAST_DAY);
        assertThat(gtfsDir.resolve("gtfs_zeta.1.zip")).exists();
        assertThat(gtfsDir.resolve("gtfs_zeta.2.zip")).exists();
        assertThat(gtfsDir.resolve("gtfs_zeta.4.zip")).doesNotExist();
        assertThat(gtfsDir.resolve("gtfs_zeta.zip")).doesNotExist();
        assertThat(gtfsDir.resolve(FeedDownloader.PREVIOUS_DIRECTORY).resolve("gtfs_zeta.zip")).exists();
        assertThat(center.statuses(DURING_ZETA)).extracting(FeedStatus::getSource, FeedStatus::getState)
                .containsExactlyInAnyOrder(tuple("zeta.1", State.OK), tuple("zeta.2", State.OK));
        assertNoPartFileLeft();
    }

    @Test
    void bundleWithAPartEndingBeforeItsCurrentZipIsRejectedAndThePartsKept() throws IOException {
        Path currentPart = zipZetaEndingIn2027(gtfsDir.resolve("gtfs_zeta.1.zip"));
        byte[] original = Files.readAllBytes(currentPart);
        Path older = tempDir.resolve("older.zip");
        GtfsTestFixtures.zipFeed("zeta", older);
        serve(HTTP_OK, Files.readAllBytes(zipBundle(Map.of("1/google_transit.zip", older))), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).startsWith("Part zeta.1: ").contains("trains a day in the next 4 weeks");
        assertThat(Files.readAllBytes(currentPart)).isEqualTo(original);
        assertNoPartFileLeft();
    }

    /** Else the damaged part would count as one without trains, and its zip in use would go. */
    @Test
    void bundleWithADamagedPartIsRejectedAndThePartsKept() throws IOException {
        byte[] original = Files.readAllBytes(zipZeta(gtfsDir.resolve("gtfs_zeta.2.zip"), text -> text));
        Path bundle = zipBundle(Map.of(
                "1/google_transit.zip", zipZetaEndingIn2027(tempDir.resolve("rail.zip")),
                "2/google_transit.zip", zipWithDamagedRoutes(tempDir.resolve("damaged.zip"))));
        serve(HTTP_OK, Files.readAllBytes(bundle), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).isEqualTo("Not a zip file, or a damaged one");
        assertThat(Files.readAllBytes(gtfsDir.resolve("gtfs_zeta.2.zip"))).isEqualTo(original);
        assertThat(gtfsDir.resolve("gtfs_zeta.1.zip")).doesNotExist();
        assertNoPartFileLeft();
    }

    /** Its routes.txt starts with a rail route and is damaged behind the first 40,000 packed bytes. */
    private static Path zipWithDamagedRoutes(Path file) throws IOException {
        StringBuilder routes = new StringBuilder("route_id,route_short_name,route_type\nR,R1,2\n");
        Random random = new Random(1);
        for (int i = 0; i < 20_000; i++) routes.append(Long.toHexString(random.nextLong())).append(",x,2\n");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("routes.txt"));
            zip.write(routes.toString().getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        byte[] bytes = Files.readAllBytes(file);
        byte[] noise = new byte[40_000];
        random.nextBytes(noise);
        System.arraycopy(noise, 0, bytes, 40_000, noise.length);
        return Files.write(file, bytes);
    }

    @Test
    void bundleWithoutRailPartsIsRejected() throws IOException {
        Path bus = zipZeta(tempDir.resolve("bus.zip"), text -> text.replace("Zeta Regional,2", "Zeta Regional,3"));
        serve(HTTP_OK, Files.readAllBytes(zipBundle(Map.of("4/google_transit.zip", bus))), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).isEqualTo("No part of the zip has rail routes");
        assertNoPartFileLeft();
    }

    @Test
    void partOfABundledFeedCountsForItsFeedAndTakesItsDownloadUrl() throws IOException {
        expectSources("austria");
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_austria.1.zip"));

        assertThat(center.statuses(DURING_ZETA)).singleElement().satisfies(status -> {
            assertThat(status.getSource()).isEqualTo("austria.1");
            assertThat(status.getDownloadUrl()).isEqualTo("https://example.org/at.zip");
        });
    }

    @Test
    void storageCountsZipsInUseAndReplacedOnesSeparately() throws IOException {
        Path current = gtfsDir.resolve("gtfs_zeta.zip");
        GtfsTestFixtures.zipFeed("zeta", current);
        Path previous = Files.createDirectories(gtfsDir.resolve(FeedDownloader.PREVIOUS_DIRECTORY))
                .resolve("gtfs_old.zip");
        zipZetaEndingIn2027(previous);
        Files.writeString(gtfsDir.resolve("list.txt"), "not a zip");

        FeedStorage storage = center.storage();

        assertThat(storage.getInUseCount()).isEqualTo(1);
        assertThat(storage.getInUseBytes()).isEqualTo(Files.size(current));
        assertThat(storage.getPreviousCount()).isEqualTo(1);
        assertThat(storage.getPreviousBytes()).isEqualTo(Files.size(previous));
    }

    @Test
    void storageWithoutPreviousDirectoryIsZero() {
        FeedStorage storage = center.storage();

        assertThat(storage.getInUseCount()).isZero();
        assertThat(storage.getPreviousBytes()).isZero();
    }

    @Test
    void gzipEncodedDownloadIsUnpacked() throws IOException {
        serve(HTTP_OK, Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), true);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
        assertThat(result.getBefore()).isNull();
        assertThat(result.getAfter().getLastServiceDate()).isEqualTo(LATER_ZETA_LAST_DAY);
    }

    @Test
    void downloadThatIsNoZipIsRejectedAndTheFeedKept() throws IOException {
        Path zip = gtfsDir.resolve("gtfs_zeta.zip");
        GtfsTestFixtures.zipFeed("zeta", zip);
        byte[] original = Files.readAllBytes(zip);
        serve(HTTP_OK, "<html>Moved</html>".getBytes(), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).contains("Not a zip");
        assertThat(Files.readAllBytes(zip)).isEqualTo(original);
        assertNoPartFileLeft();
    }

    @Test
    void downloadsAreCountedByOutcome() throws IOException {
        GtfsTestFixtures.zipFeed("zeta", gtfsDir.resolve("gtfs_zeta.zip"));
        serve(HTTP_OK, "<html>Moved</html>".getBytes(), false);

        center.download(feed(), DURING_ZETA);
        center.download(feed(), DURING_ZETA);

        assertThat(meters.get("railradius.feed.downloads").tag("outcome", "REJECTED").counter().count())
                .isEqualTo(2);
        assertThat(meters.find("railradius.feed.downloads").tag("outcome", "REPLACED").counter()).isNull();
    }

    @Test
    void expiredDownloadIsRejected() throws IOException {
        Path served = tempDir.resolve("old.zip");
        GtfsTestFixtures.zipFeed("zeta", served);
        serve(HTTP_OK, Files.readAllBytes(served), false);

        FeedDownloadResult result = center.download(feed(), AFTER_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).contains("expired");
        assertThat(gtfsDir.resolve("gtfs_zeta.zip")).doesNotExist();
        assertNoPartFileLeft();
    }

    @Test
    void downloadEndingBeforeTheCurrentFeedIsRejected() throws IOException {
        zipZetaEndingIn2027(gtfsDir.resolve("gtfs_zeta.zip"));
        Path served = tempDir.resolve("old.zip");
        GtfsTestFixtures.zipFeed("zeta", served);
        serve(HTTP_OK, Files.readAllBytes(served), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).contains("trains a day in the next 4 weeks");
        assertThat(center.statuses(DURING_ZETA).getFirst().getLastServiceDate()).isEqualTo(LATER_ZETA_LAST_DAY);
    }

    @Test
    void downloadWithoutServiceDaysIsRejected() throws IOException {
        Path served = tempDir.resolve("alpha.zip");
        GtfsTestFixtures.zipFeed("alpha", served);
        serve(HTTP_OK, Files.readAllBytes(served), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).contains("No service days");
        assertThat(gtfsDir.resolve("gtfs_zeta.zip")).doesNotExist();
    }

    @Test
    void downloadWithoutRailRoutesIsRejected() throws IOException {
        Path served = zipZeta(tempDir.resolve("bus.zip"), text -> text.replace("Zeta Regional,2", "Zeta Regional,3"));
        serve(HTTP_OK, Files.readAllBytes(served), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).contains("No rail routes");
    }

    @Test
    void muchSmallerDownloadWithTheSameTrainsReplacesTheZip() throws IOException {
        zipZeta(gtfsDir.resolve("gtfs_zeta.zip"), UnaryOperator.identity(), PADDING_BYTES);
        serve(HTTP_OK, Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), false);

        assertThat(center.download(feed(), DURING_ZETA).getOutcome()).isEqualTo(Outcome.REPLACED);
    }

    @Test
    void muchSmallerDownloadReplacesAnExpiredZip() throws IOException {
        zipZeta(gtfsDir.resolve("gtfs_zeta.zip"), UnaryOperator.identity(), PADDING_BYTES);
        serve(HTTP_OK, Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), false);

        FeedDownloadResult result = center.download(feed(), ZETA_LAST_DAY.plusDays(1));

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
        assertThat(result.getAfter().getLastServiceDate()).isEqualTo(LATER_ZETA_LAST_DAY);
    }

    @Test
    void expiredDownloadIsRejectedWhenTheCurrentZipHasExpiredToo() throws IOException {
        Path zip = gtfsDir.resolve("gtfs_zeta.zip");
        zipZeta(zip, UnaryOperator.identity(), PADDING_BYTES);
        byte[] original = Files.readAllBytes(zip);
        Path served = tempDir.resolve("zeta.zip");
        GtfsTestFixtures.zipFeed("zeta", served);
        serve(HTTP_OK, Files.readAllBytes(served), false);

        FeedDownloadResult result = center.download(feed(), AFTER_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).isEqualTo("The download expired on " + ZETA_LAST_DAY);
        assertThat(Files.readAllBytes(zip)).isEqualTo(original);
    }

    @Test
    void timetableYearInTheUrlIsFilledInWhenDownloading() throws IOException {
        serve("/timetable_2026.zip", HTTP_OK,
                Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), false);

        FeedDownloadResult result = center.download(feed("/timetable_{timetable-year}.zip"), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
    }

    @Test
    void downloadStartingAfterTodayIsRejected() throws IOException {
        Path served = tempDir.resolve("zeta.zip");
        GtfsTestFixtures.zipFeed("zeta", served);
        serve(HTTP_OK, Files.readAllBytes(served), false);

        FeedDownloadResult result = center.download(feed(), ZETA_FIRST_DAY.minusDays(1));

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).isEqualTo("The download starts on " + ZETA_FIRST_DAY);
    }

    @Test
    void httpErrorIsRejected() throws IOException {
        serve(HTTP_NOT_FOUND, "missing".getBytes(), false);

        FeedDownloadResult result = center.download(feed(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).isEqualTo("HTTP 404");
        assertNoPartFileLeft();
    }

    @Test
    void failedUrlFallsBackToTheNextOne() throws IOException {
        serve(FEED_PATH, HTTP_NOT_FOUND, "missing".getBytes(), false);
        serve(MIRROR_PATH, HTTP_OK, Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), false);

        FeedDownloadResult result = center.download(feed(FEED_PATH, MIRROR_PATH), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
        assertThat(result.getAfter().getLastServiceDate()).isEqualTo(LATER_ZETA_LAST_DAY);
    }

    @Test
    void rejectedDownloadFallsBackToTheNextUrl() throws IOException {
        serve(FEED_PATH, HTTP_OK, "<html>Moved</html>".getBytes(), false);
        serve(MIRROR_PATH, HTTP_OK, Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), false);

        FeedDownloadResult result = center.download(feed(FEED_PATH, MIRROR_PATH), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
        assertNoPartFileLeft();
    }

    @Test
    void feedWhoseUrlsAllFailIsRejectedWithEveryReason() throws IOException {
        Path zip = gtfsDir.resolve("gtfs_zeta.zip");
        GtfsTestFixtures.zipFeed("zeta", zip);
        byte[] original = Files.readAllBytes(zip);
        serve(FEED_PATH, HTTP_NOT_FOUND, "missing".getBytes(), false);
        serve(MIRROR_PATH, HTTP_OK, "<html>Moved</html>".getBytes(), false);

        FeedDownloadResult result = center.download(feed(FEED_PATH, MIRROR_PATH), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).contains("HTTP 404", "Not a zip");
        assertThat(Files.readAllBytes(zip)).isEqualTo(original);
        assertNoPartFileLeft();
    }

    @Test
    void headerSettingIsFilledInFromTheEnvironment() throws IOException {
        environment.setProperty(AUTH_SETTING, "c2VjcmV0");
        byte[] zip = Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip")));
        server.createContext(FEED_PATH, exchange -> {
            boolean authorized = "Basic c2VjcmV0".equals(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] content = authorized ? zip : new byte[0];
            exchange.sendResponseHeaders(authorized ? HTTP_OK : HTTP_UNAUTHORIZED, content.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(content);
            }
        });

        FeedDownloadResult result = center.download(feedWithAuthHeader(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REPLACED);
    }

    @Test
    void headerWithAnUnsetSettingIsRejectedAndNamesIt() throws IOException {
        serve(HTTP_OK, Files.readAllBytes(zipZetaEndingIn2027(tempDir.resolve("new.zip"))), false);

        FeedDownloadResult result = center.download(feedWithAuthHeader(), DURING_ZETA);

        assertThat(result.getOutcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.getMessage()).contains(AUTH_SETTING);
    }

    @Test
    void downloadDuringAGtfsReloadIsRefused() {
        loadProgress.start();

        assertThat(center.download(feed(), DURING_ZETA).getOutcome()).isEqualTo(Outcome.BUSY);
    }

    private void expectSources(String... sources) {
        ReflectionTestUtils.setField(center, "sources", List.of(sources));
    }

    private FeedSource feed() {
        return feed(FEED_PATH);
    }

    private FeedSource feed(String... paths) {
        String base = "http://localhost:" + server.getAddress().getPort();
        return new FeedSource("zeta", Stream.of(paths).map(path -> new FeedUrl(base + path, Map.of())).toList(),
                null);
    }

    private FeedSource feedWithAuthHeader() {
        String url = "http://localhost:" + server.getAddress().getPort() + FEED_PATH;
        return new FeedSource("zeta", List.of(new FeedUrl(url, Map.of("Authorization", AUTH_HEADER))), null);
    }

    private void serve(int statusCode, byte[] body, boolean gzip) {
        serve(FEED_PATH, statusCode, body, gzip);
    }

    private void serve(String path, int statusCode, byte[] body, boolean gzip) {
        server.createContext(path, exchange -> {
            byte[] content = gzip ? gzipped(body) : body;
            if (gzip) exchange.getResponseHeaders().add("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(statusCode, content.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(content);
            }
        });
    }

    /** A zip of GTFS zips, as Transport Victoria publishes its feed: entry name -> zip. */
    private Path zipBundle(Map<String, Path> parts) throws IOException {
        Path bundle = Files.createTempFile(tempDir, "bundle", ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(bundle))) {
            for (Map.Entry<String, Path> part : parts.entrySet()) {
                zip.putNextEntry(new ZipEntry(part.getKey()));
                Files.copy(part.getValue(), zip);
                zip.closeEntry();
            }
        }
        return bundle;
    }

    private static byte[] gzipped(byte[] body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(body);
        }
        return bytes.toByteArray();
    }

    /** zeta with its weekly services running a year longer. */
    private Path zipZetaEndingIn2027(Path zipFile) throws IOException {
        return zipZeta(zipFile, text -> text.replace("20260329", "20270329"));
    }

    /** zeta until 2026-03-01, then only its one daily train until 2027. */
    private Path zipThinnedOutZeta(Path zipFile) throws IOException {
        return zipZeta(zipFile, text -> text.replace("ALL,1,1,1,1,1,1,1,20260105,20260329",
                "ALL,1,1,1,1,1,1,1,20260105,20270329").replace("20260329", "20260301"));
    }

    private Path zipZeta(Path zipFile, UnaryOperator<String> edit) throws IOException {
        return zipZeta(zipFile, edit, 0);
    }

    /**
     * zeta running until 2027, operated by "Zeta Rail", plus one trip of {@link #EARLY_OPERATOR} running daily until
     * {@code lastDay} (YYYYMMDD). One trip of twelve is enough to count as a main operator.
     */
    private void zipZetaWithSecondOperator(Path zipFile, String lastDay) throws IOException {
        Path folder = zetaFolder(text -> text.replace("20260329", "20270329"));
        Files.writeString(folder.resolve("agency.txt"),
                "agency_id,agency_name\nZ,Zeta Rail\nE," + EARLY_OPERATOR + "\n");
        Files.writeString(folder.resolve("routes.txt"),
                "route_id,agency_id,route_short_name,route_long_name,route_type\n"
                + "ZR,Z,R9,Zeta Regional,2\nER,E,E1,Early Regional,2\n");
        appendLine(folder.resolve("trips.txt"), "ER,EARLY,ET1");
        appendLine(folder.resolve("calendar.txt"), "EARLY,1,1,1,1,1,1,1,20260105," + lastDay);
        GtfsTestFixtures.zipFolder(folder, zipFile);
    }

    private static void appendLine(Path file, String line) throws IOException {
        Files.writeString(file, line + "\n", StandardOpenOption.APPEND);
    }

    /** zeta with {@code edit} applied to every file, plus {@code paddingBytes} of random data as shapes.txt. */
    private Path zipZeta(Path zipFile, UnaryOperator<String> edit, int paddingBytes) throws IOException {
        Path folder = zetaFolder(edit);
        if (paddingBytes > 0) {
            byte[] padding = new byte[paddingBytes];
            new Random(0).nextBytes(padding);
            Files.write(folder.resolve("shapes.txt"), padding);
        }
        GtfsTestFixtures.zipFolder(folder, zipFile);
        return zipFile;
    }

    /** A copy of zeta's files with {@code edit} applied to each. */
    private Path zetaFolder(UnaryOperator<String> edit) throws IOException {
        Path folder = Files.createTempDirectory(tempDir, "zeta");
        try (Stream<Path> files = Files.list(GtfsTestFixtures.resource("gtfs-mini/zeta"))) {
            for (Path file : files.toList()) {
                Files.writeString(folder.resolve(file.getFileName()), edit.apply(Files.readString(file)));
            }
        }
        return folder;
    }

    private void assertNoPartFileLeft() throws IOException {
        try (Stream<Path> files = Files.list(gtfsDir)) {
            assertThat(files.map(Path::toString)).noneMatch(name -> name.endsWith(".part"));
        }
    }
}
