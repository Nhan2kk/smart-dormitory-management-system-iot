package fit.se.smartdormitorymanagementsystemiot.service;

import java.time.*;
import java.util.*;
import java.util.function.*;

/** Validates every hourly interval and cumulative meter continuity before financial billing. */
public final class UtilityIntervalCoverage {
  private UtilityIntervalCoverage() {}

  public static <T> boolean complete(
      List<T> readings,
      Instant from,
      Instant to,
      Function<T, Instant> timestamp,
      ToDoubleFunction<T> start,
      ToDoubleFunction<T> end,
      ToDoubleFunction<T> usage) {
    long expected = Duration.between(from, to).toHours();
    if (expected < 1 || readings.size() != expected) return false;
    var ordered = new ArrayList<>(readings);
    if (ordered.stream().anyMatch(r -> timestamp.apply(r) == null)) return false;
    ordered.sort(Comparator.comparing(timestamp));
    double previous = Double.NaN;
    for (int i = 0; i < ordered.size(); i++) {
      T r = ordered.get(i);
      if (!timestamp.apply(r).equals(from.plusSeconds((i + 1) * 3600L))) return false;
      double a = start.applyAsDouble(r), b = end.applyAsDouble(r), c = usage.applyAsDouble(r);
      if (!Double.isFinite(a)
          || !Double.isFinite(b)
          || !Double.isFinite(c)
          || a < 0
          || b < a
          || c < 0) return false;
      if (Math.abs((b - a) - c) > 0.00001 || (i > 0 && Math.abs(a - previous) > 0.00001))
        return false;
      previous = b;
    }
    return true;
  }
}
