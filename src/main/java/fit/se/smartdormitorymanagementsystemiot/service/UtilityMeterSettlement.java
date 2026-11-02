package fit.se.smartdormitorymanagementsystemiot.service;

import java.time.*;
import java.util.*;
import java.util.function.*;

/**
 * Tính lượng tiêu thụ của một kỳ chốt từ chỉ số công tơ cộng dồn, chịu được giờ bị thiếu.
 *
 * <p>Lượng của kỳ = tổng {@code consumption} các giờ có số đo + phần chênh chỉ số giữa hai bản ghi liền
 * nhau (phần dùng trong lúc thiết bị mất điện/mất mạng, công tơ vẫn đếm). Chỉ số đầu kỳ lấy từ bản ghi cuối
 * cùng trước kỳ ({@code baseline}) để các kỳ nối tiếp không mất hay cộng trùng phần chênh. Khi chỉ số
 * giảm (công tơ bị reset) phần chênh không xác định nên tính 0 và đếm vào {@code meterResets}.
 */
public final class UtilityMeterSettlement {
  private static final double EPSILON = 0.000001;

  /** Kết quả chốt một loại (điện hoặc nước). */
  public record Result(
      boolean billable,
      double consumption,
      Double startMeter,
      Double endMeter,
      int coveredHours,
      long expectedHours,
      double gapUsage,
      int meterResets) {
    public long missingHours() {
      return Math.max(0, expectedHours - coveredHours);
    }
  }

  private UtilityMeterSettlement() {}

  /**
   * @param includeGaps {@code true} cộng phần chênh chỉ số giữa các bản ghi (điện); {@code false} chỉ cộng
   *     các giờ có số đo (nước: cảm biến xung không đếm khi ESP32 tắt nên phần chênh không có nghĩa).
   */
  public static <T> Result settle(
      List<T> readings,
      Optional<T> baseline,
      Instant from,
      Instant to,
      boolean includeGaps,
      Function<T, Instant> timestamp,
      ToDoubleFunction<T> start,
      ToDoubleFunction<T> end,
      ToDoubleFunction<T> usage) {
    long expected = Math.max(0, Duration.between(from, to).toHours());
    var ordered =
        readings.stream()
            .filter(r -> timestamp.apply(r) != null && valid(r, start, end))
            .sorted(Comparator.comparing(timestamp))
            .toList();
    if (ordered.isEmpty()) return new Result(false, 0, null, null, 0, expected, 0, 0);

    Double previousEnd =
        baseline.filter(r -> valid(r, start, end)).map(r -> end.applyAsDouble(r)).orElse(null);
    double startMeter = previousEnd != null ? previousEnd : start.applyAsDouble(ordered.getFirst());
    double total = 0;
    double gaps = 0;
    int resets = 0;
    for (T r : ordered) {
      double a = start.applyAsDouble(r);
      double b = end.applyAsDouble(r);
      if (previousEnd != null) {
        double jump = a - previousEnd;
        if (jump < -EPSILON) resets++;
        else if (jump > EPSILON && includeGaps) gaps += jump;
      }
      double used = usage.applyAsDouble(r);
      if (!Double.isFinite(used) || used < 0) used = Math.max(0, b - a);
      if (b < a - EPSILON) resets++;
      total += used;
      previousEnd = b;
    }
    return new Result(
        true,
        round(total + gaps),
        round(startMeter),
        round(end.applyAsDouble(ordered.getLast())),
        ordered.size(),
        expected,
        round(gaps),
        resets);
  }

  private static <T> boolean valid(T r, ToDoubleFunction<T> start, ToDoubleFunction<T> end) {
    double a = start.applyAsDouble(r), b = end.applyAsDouble(r);
    return Double.isFinite(a) && Double.isFinite(b) && a >= 0 && b >= 0;
  }

  /** Bỏ nhiễu dấu phẩy động khi cộng nhiều số lẻ; công tơ chỉ chính xác tới 0,001. */
  private static double round(double value) {
    return Math.round(value * 1_000_000d) / 1_000_000d;
  }
}
