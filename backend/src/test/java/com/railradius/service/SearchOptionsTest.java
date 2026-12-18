package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchOptionsTest {

    private static final String START_ID = "alpha:A1";

    @Test
    void missingWaitsFallBackToNoMinimumAndThreeHoursMaximum() {
        assertThat(SearchOptions.of(START_ID, 2, null, null, null, null))
                .isEqualTo(new SearchOptions(START_ID, 2, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS));
    }

    @Test
    void givenWaitsAreKept() {
        assertThat(SearchOptions.of(START_ID, 2, 5, 60, null, null))
                .isEqualTo(new SearchOptions(START_ID, 2, 5, 60, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS));
    }

    @Test
    void aMissingModeIsLiveAndANamedOneIsKept() {
        assertThat(SearchOptions.of(START_ID, 2, null, null, null, null).mode()).isEqualTo(NetworkMode.LIVE);
        assertThat(SearchOptions.of(START_ID, 2, null, null, "live", null).mode()).isEqualTo(NetworkMode.LIVE);
        assertThat(SearchOptions.of(START_ID, 2, null, null, "theoretical", null).mode())
                .isEqualTo(NetworkMode.THEORETICAL);
    }

    // #274
    @Test
    void aMissingHorizonIsFourWeeksAndANamedOneIsKept() {
        assertThat(SearchOptions.of(START_ID, 2, null, null, null, null).horizon()).isEqualTo(SearchHorizon.FOUR_WEEKS);
        assertThat(SearchOptions.of(START_ID, 2, null, null, null, "4w").horizon()).isEqualTo(SearchHorizon.FOUR_WEEKS);
        assertThat(SearchOptions.of(START_ID, 2, null, null, null, "all").horizon())
                .isEqualTo(SearchHorizon.WHOLE_TIMETABLE);
    }

    @Test
    void anUnknownHorizonIsRejected() {
        assertThatThrownBy(() -> SearchOptions.of(START_ID, 2, null, null, null, "1y"))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("horizon");
    }

    @Test
    void theHorizonTellsSearchesApart() {
        SearchOptions fourWeeks = SearchOptions.of(START_ID, 2, null, null, null, "4w");
        SearchOptions whole = SearchOptions.of(START_ID, 2, null, null, null, "all");

        assertThat(fourWeeks).isNotEqualTo(whole);
        assertThat(fourWeeks.label()).isNotEqualTo(whole.label());
        assertThat(whole.withMaxTransfers(3).horizon()).isEqualTo(SearchHorizon.WHOLE_TIMETABLE);
    }

    @Test
    void anUnknownModeIsRejected() {
        assertThatThrownBy(() -> SearchOptions.of(START_ID, 2, null, null, "Theoretical", null))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("mode");
    }

    @Test
    void theModeTellsSearchesApart() {
        SearchOptions live = new SearchOptions(START_ID, 2, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);
        SearchOptions theoretical = new SearchOptions(START_ID, 2, 0, 180, NetworkMode.THEORETICAL,
                SearchHorizon.FOUR_WEEKS);

        assertThat(live).isNotEqualTo(theoretical);
        assertThat(theoretical.withMaxTransfers(3).mode()).isEqualTo(NetworkMode.THEORETICAL);
    }

    @Test
    void optionsAtTheBoundsAreAllowed() {
        assertThatCode(() -> new SearchOptions(START_ID, 0, 0, 0, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS)).doesNotThrowAnyException();
        assertThatCode(() -> new SearchOptions(START_ID, SearchOptions.MAX_TRANSFERS,
                SearchOptions.MAX_TRANSFER_WAIT_MINUTES, SearchOptions.MAX_TRANSFER_WAIT_MINUTES, NetworkMode.LIVE,
                        SearchHorizon.FOUR_WEEKS))
                .doesNotThrowAnyException();
    }

    @Test
    void transfersOutsideTheBoundsAreRejected() {
        assertThatThrownBy(() -> new SearchOptions(START_ID, -1, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("Changes");
        assertThatThrownBy(() -> new SearchOptions(START_ID, SearchOptions.MAX_TRANSFERS + 1, 0, 180,
                NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS))
                .isInstanceOf(SearchRefusal.class);
    }

    @Test
    void waitsOutsideTheBoundsOrMinimumAboveMaximumAreRejected() {
        assertThatThrownBy(() -> new SearchOptions(START_ID, 1, -1, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("wait at changes");
        assertThatThrownBy(() -> new SearchOptions(START_ID, 1, 0, SearchOptions.MAX_TRANSFER_WAIT_MINUTES + 1,
                NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS))
                .isInstanceOf(SearchRefusal.class);
        assertThatThrownBy(() -> new SearchOptions(START_ID, 1, 30, 20, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS))
                .isInstanceOf(SearchRefusal.class);
    }

    @Test
    void moreTransfersKeepTheRestAndStayWithinTheBounds() {
        SearchOptions options = new SearchOptions(START_ID, 1, 5, 60, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);

        assertThat(options.withMaxTransfers(3)).isEqualTo(new SearchOptions(START_ID, 3, 5, 60, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS));
        assertThatThrownBy(() -> options.withMaxTransfers(SearchOptions.MAX_TRANSFERS + 1))
                .isInstanceOf(SearchRefusal.class);
    }
}
