package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RunGridTest {

    // Cells are 0.01 degrees: points 0 to 2 share one, 3 and 4 lie in the next east of it, 5 comes back to the first
    // and 6 and 7, the last run, lie three cells further east
    private static final double[] LONS = {16.001, 16.002, 16.003, 16.012, 16.013, 16.004, 16.051, 16.052};

    private final RunGrid grid = new RunGrid(LONS.length, p -> CellGrid.entry(48.0, LONS[p], 0));

    @Test
    void theCellsPointsComeInAscendingOrderCellByCell() {
        assertThat(visited(16.005, 100)).containsExactly(0, 1, 2, 5);
        assertThat(visited(16.01, 200)).as("both sides of a border").containsExactly(0, 1, 2, 5, 3, 4);
    }

    @Test
    void theLastRunEndsAtTheLastPoint() {
        assertThat(visited(16.055, 100)).containsExactly(6, 7);
    }

    @Test
    void theSearchStopsAtTheFirstPointTheTestHoldsFor() {
        List<Integer> tested = new ArrayList<>();

        assertThat(grid.anyNear(48.0, 16.005, 100, p -> tested.add(p) && p == 1)).isTrue();
        assertThat(tested).containsExactly(0, 1);
        assertThat(grid.anyNear(48.0, 16.005, 100, p -> p == 3)).as("in the next cell").isFalse();
    }

    private List<Integer> visited(double lon, double radiusMeters) {
        List<Integer> points = new ArrayList<>();
        grid.anyNear(48.0, lon, radiusMeters, p -> !points.add(p));
        return points;
    }
}
