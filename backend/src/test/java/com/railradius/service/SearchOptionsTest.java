package com.railradius.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchOptionsTest {

    private static final String START_ID = "alpha:A1";

    @Test
    void missingWaitsFallBackToNoMinimumAndThreeHoursMaximum() {
        assertThat(SearchOptions.of(START_ID, 2, null, null, null))
                .isEqualTo(new SearchOptions(START_ID, 2, 0, 180, NetworkMode.LIVE));
    }

    @Test
    void givenWaitsAreKept() {
        assertThat(SearchOptions.of(START_ID, 2, 5, 60, null))
                .isEqualTo(new SearchOptions(START_ID, 2, 5, 60, NetworkMode.LIVE));
    }

    @Test
    void aMissingModeIsLiveAndANamedOneIsKept() {
        assertThat(SearchOptions.of(START_ID, 2, null, null, null).mode()).isEqualTo(NetworkMode.LIVE);
        assertThat(SearchOptions.of(START_ID, 2, null, null, "live").mode()).isEqualTo(NetworkMode.LIVE);
        assertThat(SearchOptions.of(START_ID, 2, null, null, "theoretical").mode()).isEqualTo(NetworkMode.THEORETICAL);
    }

    @Test
    void anUnknownModeIsRejected() {
        assertThatThrownBy(() -> SearchOptions.of(START_ID, 2, null, null, "Theoretical"))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("mode");
    }

    @Test
    void theModeTellsSearchesApart() {
        SearchOptions live = new SearchOptions(START_ID, 2, 0, 180, NetworkMode.LIVE);
        SearchOptions theoretical = new SearchOptions(START_ID, 2, 0, 180, NetworkMode.THEORETICAL);

        assertThat(live).isNotEqualTo(theoretical);
        assertThat(theoretical.withMaxTransfers(3).mode()).isEqualTo(NetworkMode.THEORETICAL);
    }

    @Test
    void optionsAtTheBoundsAreAllowed() {
        assertThatCode(() -> new SearchOptions(START_ID, 0, 0, 0, NetworkMode.LIVE)).doesNotThrowAnyException();
        assertThatCode(() -> new SearchOptions(START_ID, SearchOptions.MAX_TRANSFERS,
                SearchOptions.MAX_TRANSFER_WAIT_MINUTES, SearchOptions.MAX_TRANSFER_WAIT_MINUTES, NetworkMode.LIVE))
                .doesNotThrowAnyException();
    }

    @Test
    void transfersOutsideTheBoundsAreRejected() {
        assertThatThrownBy(() -> new SearchOptions(START_ID, -1, 0, 180, NetworkMode.LIVE))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("Changes");
        assertThatThrownBy(() -> new SearchOptions(START_ID, SearchOptions.MAX_TRANSFERS + 1, 0, 180, NetworkMode.LIVE))
                .isInstanceOf(SearchRefusal.class);
    }

    @Test
    void waitsOutsideTheBoundsOrMinimumAboveMaximumAreRejected() {
        assertThatThrownBy(() -> new SearchOptions(START_ID, 1, -1, 180, NetworkMode.LIVE))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("wait at changes");
        assertThatThrownBy(() -> new SearchOptions(START_ID, 1, 0, SearchOptions.MAX_TRANSFER_WAIT_MINUTES + 1,
                NetworkMode.LIVE))
                .isInstanceOf(SearchRefusal.class);
        assertThatThrownBy(() -> new SearchOptions(START_ID, 1, 30, 20, NetworkMode.LIVE))
                .isInstanceOf(SearchRefusal.class);
    }

    @Test
    void moreTransfersKeepTheRestAndStayWithinTheBounds() {
        SearchOptions options = new SearchOptions(START_ID, 1, 5, 60, NetworkMode.LIVE);

        assertThat(options.withMaxTransfers(3)).isEqualTo(new SearchOptions(START_ID, 3, 5, 60, NetworkMode.LIVE));
        assertThatThrownBy(() -> options.withMaxTransfers(SearchOptions.MAX_TRANSFERS + 1))
                .isInstanceOf(SearchRefusal.class);
    }
}
