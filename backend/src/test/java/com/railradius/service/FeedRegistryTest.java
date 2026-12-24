package com.railradius.service;

import com.railradius.service.FeedRegistry.FeedHold;
import com.railradius.service.FeedRegistry.FeedSource;
import com.railradius.service.FeedRegistry.FeedUrl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeedRegistryTest {

    @Test
    void lineWithHeadersParsesIntoUrlAndHeaders() {
        FeedSource feed = parseOne("finland;https://example.org/f.zip;Accept-Encoding: gzip|X-User: Rail");

        assertThat(feed.source()).isEqualTo("finland");
        assertThat(feed.urls()).containsExactly(new FeedUrl("https://example.org/f.zip",
                Map.of("Accept-Encoding", "gzip", "X-User", "Rail")));
    }

    @Test
    void lineWithoutHeadersHasNone() {
        assertThat(parseOne("germany;https://example.org/de").urls().getFirst().headers()).isEmpty();
    }

    @Test
    void lineWithoutUrlIsInvalid() {
        assertThatThrownBy(() -> parseOne("austria")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void messageAboutAnInvalidLineNamesTheFeedButNotItsAddress() {
        assertThatThrownBy(() -> parseOne("austria;https://example.org/s3cret;X-User: Rail;more"))
                .hasMessageContaining("austria").message().doesNotContain("example.org", "s3cret");
        assertThatThrownBy(() -> parseOne("austria;https://example.org/s3cret;no header"))
                .hasMessageContaining("austria").message().doesNotContain("example.org", "s3cret");
    }

    @Test
    void sourceOnSeveralLinesGetsFallbackUrlsInLineOrder() {
        Map<String, FeedSource> feeds = FeedRegistry.parseAll(List.of(
                "serbia;https://primary.example/rs.zip",
                "germany;https://example.org/de",
                "serbia;https://mirror.example/rs.zip;X-User: Rail"));

        assertThat(feeds.get("serbia").urls()).extracting(FeedUrl::url)
                .containsExactly("https://primary.example/rs.zip", "https://mirror.example/rs.zip");
        assertThat(feeds.get("germany").urls()).hasSize(1);
    }

    @Test
    void holdLineHoldsTheFeedUntilItsLastDay() {
        FeedSource feed = FeedRegistry.parseAll(List.of(
                "lithuania;https://example.org/lt.zip",
                "lithuania;hold;2027-01-21;The new zip has the old timetable")).get("lithuania");

        assertThat(feed.urls()).hasSize(1);
        assertThat(feed.holdOn(LocalDate.of(2027, 1, 21)))
                .contains(new FeedHold(LocalDate.of(2027, 1, 21), "The new zip has the old timetable"));
        assertThat(feed.holdOn(LocalDate.of(2027, 1, 22))).isEmpty();
    }

    @Test
    void holdLineWithoutLastDayOrReasonOrUrlIsInvalid() {
        String url = "greece;https://example.org/gr.zip";

        assertThatThrownBy(() -> FeedRegistry.parseAll(List.of(url, "greece;hold;2026-12-31")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> FeedRegistry.parseAll(List.of(url, "greece;hold;New Year;Fewer trains")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> parseOne("greece;hold;2026-12-31;Fewer trains"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void timetableYearInAUrlChangesOnTheDayOfTheTimetableChange() {
        FeedUrl url = parseOne("austria;https://example.org/{timetable-year}/at_{timetable-year}.zip;X-User: Rail")
                .urls().getFirst();

        assertThat(url.on(LocalDate.of(2026, 12, 12)))
                .isEqualTo(new FeedUrl("https://example.org/2026/at_2026.zip", Map.of("X-User", "Rail")));
        assertThat(url.on(LocalDate.of(2026, 12, 13)).url()).isEqualTo("https://example.org/2027/at_2027.zip");
        assertThat(url.on(LocalDate.of(2027, 1, 1)).url()).isEqualTo("https://example.org/2027/at_2027.zip");
    }

    @Test
    void timetableChangesAfterTheSecondSaturdayWhenDecemberStartsOnASunday() {
        FeedUrl url = new FeedUrl("https://example.org/{timetable-year}.zip", Map.of());

        assertThat(url.on(LocalDate.of(2024, 12, 14)).url()).isEqualTo("https://example.org/2024.zip");
        assertThat(url.on(LocalDate.of(2024, 12, 15)).url()).isEqualTo("https://example.org/2025.zip");
    }

    @Test
    void feedListFileIsReadWithoutComments(@TempDir Path tempDir) throws IOException {
        Path file = Files.writeString(tempDir.resolve("gtfs-feeds.txt"), """
                # Format: source;url[;Header: value|Header: value]
                latvia;https://example.org/lv.zip;User-Agent: RailRadius

                latvia;https://mirror.example/lv.zip
                """);

        FeedRegistry registry = new FeedRegistry(file.toString());

        assertThat(registry.sources()).containsExactly("latvia");
        assertThat(registry.of("latvia").orElseThrow().urls().getFirst().headers())
                .containsEntry("User-Agent", "RailRadius");
        assertThat(registry.of("albania")).isEmpty();
    }

    @Test
    void missingFeedListMeansNoFeedHasADownloadUrl(@TempDir Path tempDir) {
        FeedRegistry registry = new FeedRegistry(tempDir.resolve("gtfs-feeds.txt").toString());

        assertThat(registry.sources()).isEmpty();
    }

    private static FeedSource parseOne(String line) {
        return FeedRegistry.parseAll(List.of(line)).values().iterator().next();
    }
}
