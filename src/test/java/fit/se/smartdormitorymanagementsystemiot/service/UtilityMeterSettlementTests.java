package fit.se.smartdormitorymanagementsystemiot.service;

import static org.junit.jupiter.api.Assertions.*;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class UtilityMeterSettlementTests {
  record Reading(Instant at, double start, double end, double used) {}

  Instant from = Instant.parse("2026-01-31T17:00:00Z");
  Instant to = from.plusSeconds(4 * 3600);

  Reading hour(int index, double start, double end) {
    return new Reading(from.plusSeconds(index * 3600L), start, end, end - start);
  }

  UtilityMeterSettlement.Result electric(List<Reading> data, Reading baseline) {
    return UtilityMeterSettlement.settle(
        data, Optional.ofNullable(baseline), from, to, true,
        Reading::at, Reading::start, Reading::end, Reading::used);
  }

  @Test
  void fullCoverageEqualsSumOfHours() {
    var r = electric(List.of(hour(1, 100, 101), hour(2, 101, 103), hour(3, 103, 104), hour(4, 104, 106)), null);
    assertTrue(r.billable());
    assertEquals(6, r.consumption(), 1e-9);
    assertEquals(0, r.gapUsage(), 1e-9);
    assertEquals(0, r.missingHours());
    assertEquals(100, r.startMeter());
    assertEquals(106, r.endMeter());
  }

  @Test
  void missingHoursStillCountMeterJump() {
    // Mất điện ESP32 giờ 2-3, phòng vẫn dùng 3 kWh: công tơ nhảy từ 101 lên 104.
    var r = electric(List.of(hour(1, 100, 101), hour(4, 104, 105)), null);
    assertTrue(r.billable());
    assertEquals(5, r.consumption(), 1e-9);
    assertEquals(3, r.gapUsage(), 1e-9);
    assertEquals(2, r.missingHours());
  }

  @Test
  void baselineFromPreviousPeriodChainsPeriods() {
    var r = electric(List.of(hour(2, 103, 104)), new Reading(from, 99, 100, 1));
    assertEquals(4, r.consumption(), 1e-9);
    assertEquals(100, r.startMeter());
  }

  @Test
  void meterResetIsNotNegative() {
    var r = electric(List.of(hour(1, 100, 101), hour(2, 0, 1)), null);
    assertEquals(2, r.consumption(), 1e-9);
    assertEquals(1, r.meterResets());
  }

  @Test
  void waterIgnoresGaps() {
    var r = UtilityMeterSettlement.settle(
        List.of(hour(1, 1.0, 1.1), hour(4, 1.3, 1.4)), Optional.empty(), from, to, false,
        Reading::at, Reading::start, Reading::end, Reading::used);
    assertEquals(0.2, r.consumption(), 1e-9);
    assertEquals(0, r.gapUsage(), 1e-9);
  }

  @Test
  void noReadingIsNotBillable() {
    var r = electric(List.of(), new Reading(from, 99, 100, 1));
    assertFalse(r.billable());
    assertEquals(4, r.missingHours());
  }

  @Test
  void invalidReadingsAreSkipped() {
    var r = electric(List.of(hour(1, 100, 101), new Reading(from.plusSeconds(7200), 101, Double.NaN, 1)), null);
    assertEquals(1, r.coveredHours());
    assertEquals(1, r.consumption(), 1e-9);
  }
}
