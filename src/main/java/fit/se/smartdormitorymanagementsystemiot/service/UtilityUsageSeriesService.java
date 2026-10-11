package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.dto.UtilityUsageSeriesDto;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;

/** Tổng tiêu thụ điện nước toàn KTX theo giờ hoặc theo ngày, gom nhóm ngay trong MongoDB. */
@Service
public class UtilityUsageSeriesService {
    private static final String VN_TIMEZONE = "Asia/Ho_Chi_Minh";
    private static final ZoneId VN_ZONE = ZoneId.of(VN_TIMEZONE);
    private static final long MAX_DAYS = 400;

    private final MongoTemplate mongoTemplate;

    public UtilityUsageSeriesService(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    public UtilityUsageSeriesDto getSeries(String fromValue, String toValue, String unitValue) {
        LocalDate from = parseDate(fromValue, "from");
        LocalDate to = parseDate(toValue, "to");
        if (to.isBefore(from)) throw new IllegalArgumentException("from must be on or before to");
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) {
            throw new IllegalArgumentException("range must not exceed " + MAX_DAYS + " days");
        }
        String unit = unitValue == null || unitValue.isBlank() ? "DAY" : unitValue.trim().toUpperCase(Locale.ROOT);
        if (!unit.equals("DAY") && !unit.equals("HOUR")) {
            throw new IllegalArgumentException("unit must be HOUR or DAY");
        }

        Instant start = from.atStartOfDay(VN_ZONE).toInstant();
        Instant end = to.plusDays(1).atStartOfDay(VN_ZONE).toInstant();
        String format = unit.equals("HOUR") ? "%Y-%m-%dT%H" : "%Y-%m-%d";

        Map<String, double[]> totals = new TreeMap<>();
        sumByBucket("electricity_hourly_readings", "$metrics.consumptionKwh", start, end, format)
                .forEach((bucket, value) -> totals.computeIfAbsent(bucket, key -> new double[2])[0] = value);
        sumByBucket("water_hourly_readings", "$metrics.consumptionM3", start, end, format)
                .forEach((bucket, value) -> totals.computeIfAbsent(bucket, key -> new double[2])[1] = value);

        List<UtilityUsageSeriesDto.Point> points = new ArrayList<>();
        totals.forEach((bucket, value) -> points.add(new UtilityUsageSeriesDto.Point(
                bucket, Math.round(value[0] * 1000.0) / 1000.0, Math.round(value[1] * 10000.0) / 10000.0)));
        return new UtilityUsageSeriesDto(unit, points);
    }

    private Map<String, Double> sumByBucket(
            String collection, String valueField, Instant start, Instant end, String format) {
        List<Document> pipeline = List.of(
                new Document("$match", new Document("recordedAt",
                        new Document("$gte", Date.from(start)).append("$lt", Date.from(end)))),
                new Document("$group", new Document("_id",
                        new Document("$dateToString", new Document("format", format)
                                .append("date", "$recordedAt")
                                .append("timezone", VN_TIMEZONE)))
                        .append("total", new Document("$sum", valueField))));
        Map<String, Double> result = new TreeMap<>();
        for (Document row : mongoTemplate.getCollection(collection).aggregate(pipeline)) {
            Number total = row.get("total", Number.class);
            result.put(row.getString("_id"), total == null ? 0.0 : total.doubleValue());
        }
        return result;
    }

    private static LocalDate parseDate(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException(field + " must be YYYY-MM-DD");
        }
    }
}
