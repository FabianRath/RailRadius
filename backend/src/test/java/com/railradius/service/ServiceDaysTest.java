package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class ServiceDaysTest {

    @Test
    void servicesRunningOnTheSameDayShareIt() {
        assertThat(days(100, 101).intersect(days(101, 200), 0).isEmpty()).isFalse();
        assertThat(days(100, 101).intersect(days(102, 200), 0).isEmpty()).isTrue();
    }

    @Test
    void nextDayShiftWorksAcrossAWordBoundary() {
        // Day 127 is the last bit of one word, day 128 the first of the next
        assertThat(days(127).intersect(days(128), 1).epochDays()).containsExactly(127);
        assertThat(days(127).intersect(days(128), 0).isEmpty()).isTrue();
        assertThat(days(128).intersect(days(127), 1).isEmpty()).isTrue();
    }

    @Test
    void negativeEpochDaysAreStored() {
        assertThat(days(-1).intersect(days(0), 1).epochDays()).containsExactly(-1);
    }

    @Test
    void intersectKeepsTheDaysOnWhichTheLaterServiceRunsShiftedDaysLater() {
        assertThat(days(100, 101, 102).intersect(days(101, 103), 1).epochDays()).containsExactly(100, 102);
        assertThat(days(127, 128).intersect(days(128), 0).epochDays()).containsExactly(128);
        assertThat(days(100).intersect(days(102), 1).isEmpty()).isTrue();
    }

    @Test
    void intersectWithANegativeShiftKeepsTheDaysAfterTheOtherServices() {
        assertThat(days(0, 5, 64, 129).intersect(days(4, 63, 128), -1).epochDays()).containsExactly(5, 64, 129);
        assertThat(ServiceDays.EVERY_DAY.intersect(days(63, 100), -2).epochDays()).containsExactly(65, 102);
    }

    @Test
    void intersectWithEveryDayKeepsTheOtherSidesDays() {
        assertThat(ServiceDays.EVERY_DAY.intersect(days(128), 1).epochDays()).containsExactly(127);
        assertThat(days(5).intersect(ServiceDays.EVERY_DAY, 1).epochDays()).containsExactly(5);
        assertThat(ServiceDays.EVERY_DAY.intersect(ServiceDays.EVERY_DAY, 0)).isSameAs(ServiceDays.EVERY_DAY);
        assertThat(ServiceDays.EVERY_DAY.isEmpty()).isFalse();
    }

    // The order of trips that are alike but for their days (ContentOrder)
    @Test
    void theServiceThatRunsOnTheFirstDayOnlyOneHasComesFirst() {
        assertThat(days(5, 200).compareFirstToRun(days(5, 300))).isNegative();
        assertThat(days(5, 300).compareFirstToRun(days(5, 200))).isPositive();
        assertThat(days(63).compareFirstToRun(days(64))).isNegative();
        assertThat(days(200).compareFirstToRun(days(5, 200))).isPositive();
        assertThat(days(5, 200).compareFirstToRun(days(5, 200))).isZero();
        assertThat(ServiceDays.EVERY_DAY.compareFirstToRun(days(5))).isNegative();
        assertThat(days(5).compareFirstToRun(ServiceDays.EVERY_DAY)).isPositive();
    }

    @Test
    void fromKeepsTheDaysOnAndAfterTheGivenDay() {
        assertThat(days(5, 127, 128, 200).from(128).epochDays()).containsExactly(128, 200);
        assertThat(days(5, 6).from(-100).epochDays()).containsExactly(5, 6);
        assertThat(days(5, 6).from(7).isEmpty()).isTrue();
        assertThat(ServiceDays.EVERY_DAY.from(7)).isSameAs(ServiceDays.EVERY_DAY);
    }

    @Test
    void beforeKeepsTheDaysBeforeTheGivenDay() {
        assertThat(days(5, 127, 128, 200).before(128).epochDays()).containsExactly(5, 127);
        assertThat(days(5, 6).before(64).epochDays()).containsExactly(5, 6);
        assertThat(days(5, 6).before(1000).epochDays()).containsExactly(5, 6);
        assertThat(days(5, 6).before(5).isEmpty()).isTrue();
        assertThat(days(130).before(-100).isEmpty()).isTrue();
        assertThat(ServiceDays.EVERY_DAY.before(7)).isSameAs(ServiceDays.EVERY_DAY);
    }

    @Test
    void unionHoldsTheDaysOfBothServices() {
        assertThat(days(5, 6).union(days(130)).epochDays()).containsExactly(5, 6, 130);
        assertThat(days(130).union(days(5)).epochDays()).containsExactly(5, 130);
        assertThat(days(5).union(ServiceDays.EVERY_DAY)).isSameAs(ServiceDays.EVERY_DAY);
    }

    @Test
    void movedLaterKeepsEveryDayAsItIs() {
        assertThat(days(5, 130).movedLater(1).epochDays()).containsExactly(6, 131);
        assertThat(ServiceDays.EVERY_DAY.movedLater(1)).isSameAs(ServiceDays.EVERY_DAY);
    }

    @Test
    void minusKeepsTheDaysOnWhichTheOtherDoesNotRun() {
        assertThat(days(5, 6, 130).minus(days(6)).epochDays()).containsExactly(5, 130);
        assertThat(days(5).minus(ServiceDays.EVERY_DAY).isEmpty()).isTrue();
        assertThat(ServiceDays.EVERY_DAY.minus(days(5))).isSameAs(ServiceDays.EVERY_DAY);
    }

    private static ServiceDays days(int... epochDays) {
        int baseDay = -10;
        BitSet bits = new BitSet();
        for (int day : epochDays) {
            bits.set(day - baseDay);
        }
        return ServiceDays.of(bits, baseDay);
    }

    @Test
    void steppingThroughAndCountingFromADayAgreeWithTheEpochDays() {
        Random random = new Random(1);
        for (int i = 0; i < 1000; i++) {
            BitSet bits = new BitSet();
            for (int k = random.nextInt(1, 20); k > 0; k--) bits.set(random.nextInt(300));
            ServiceDays days = ServiceDays.of(bits, random.nextInt(-200, 20_000));
            List<Integer> found = new ArrayList<>();
            for (int day = days.firstEpochDay(); day != ServiceDays.NO_DAY; day = days.nextEpochDay(day + 1)) {
                found.add(day);
            }
            assertThat(found).isEqualTo(days.epochDays().boxed().toList()).hasSize(days.dayCount());
            int from = days.firstEpochDay() + random.nextInt(-70, 370);
            assertThat(days.dayCountFrom(from)).isEqualTo(days.from(from).dayCount());
        }
        assertThat(ServiceDays.EVERY_DAY.nextEpochDay(0)).isEqualTo(ServiceDays.NO_DAY);
    }
}
