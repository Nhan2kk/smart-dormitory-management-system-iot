package fit.se.smartdormitorymanagementsystemiot.service;

import static org.junit.jupiter.api.Assertions.*;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class UtilityIntervalCoverageTests {
  record Reading(Instant at, double start, double end, double used) {}

  Instant from = Instant.parse("2026-01-31T17:00:00Z");
  Instant to = from.plusSeconds(7200);
  Reading first = new Reading(from.plusSeconds(3600), 100, 101, 1);
  Reading second = new Reading(to, 101, 103, 2);

  boolean valid(List<Reading> data) {
    return UtilityIntervalCoverage.complete(
        data, from, to, Reading::at, Reading::start, Reading::end, Reading::used);
  }

  @Test
  void completeContinuousIntervalsIncludeEndExcludeStart() {
    assertTrue(valid(List.of(second, first)));
  }

  @Test
  void missingReadingFails() {
    assertFalse(valid(List.of(first)));
  }

  @Test
  void duplicateHourFails() {
    assertFalse(valid(List.of(first, first)));
  }

  @Test
  void wrongBoundaryFails() {
    assertFalse(valid(List.of(new Reading(from, 100, 101, 1), first)));
  }

  @Test
  void resetMeterFails() {
    assertFalse(valid(List.of(first, new Reading(to, 0, 1, 1))));
  }

  @Test
  void usageMismatchFails() {
    assertFalse(valid(List.of(first, new Reading(to, 101, 103, 3))));
  }

  @Test
  void invalidNumberFails() {
    assertFalse(valid(List.of(first, new Reading(to, 101, Double.NaN, 2))));
  }
}
