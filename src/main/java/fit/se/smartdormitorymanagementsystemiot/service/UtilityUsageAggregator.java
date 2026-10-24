package fit.se.smartdormitorymanagementsystemiot.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

/**
 * Cộng dồn số đo điện/nước theo giờ ngay trong MongoDB (aggregation) thay vì nạp từng bản ghi vào
 * bộ nhớ. Mỗi tháng có khoảng 30 phòng × 744 giờ bản ghi cho mỗi loại; nạp hết vào heap đã làm dịch vụ
 * hết bộ nhớ (OutOfMemoryError). Kết quả trả về chỉ còn vài chục dòng (theo phòng hoặc theo tháng).
 */
@Component
public class UtilityUsageAggregator {
    private static final String TIME_ZONE = "Asia/Ho_Chi_Minh";

    /** Một loại số đo: collection và tên trường sản lượng / chỉ số đầu / chỉ số cuối. */
    public enum Kind {
        ELECTRICITY("electricity_hourly_readings", "metrics.consumptionKwh", "metrics.startKwh", "metrics.endKwh"),
        WATER("water_hourly_readings", "metrics.consumptionM3", "metrics.startM3", "metrics.endM3");

        private final String collection;
        private final String consumption;
        private final String start;
        private final String end;

        Kind(String collection, String consumption, String start, String end) {
            this.collection = collection;
            this.consumption = consumption;
            this.start = start;
            this.end = end;
        }
    }

    /** Tổng hợp của một phòng trong khoảng lọc. */
    public record RoomUsage(
            String roomCode,
            String buildingCode,
            int floor,
            int occupantsCount,
            boolean hasData,
            double consumption,
            double start,
            double end,
            Instant lastReportedAt,
            String anomalyNote) {
        public boolean hasAnomaly() {
            return anomalyNote != null;
        }
    }

    /** Tổng hợp toàn khoảng lọc: sản lượng, số bản ghi bất thường, các phòng và thiết bị có số đo. */
    public record Totals(double consumption, long anomalies, Set<String> rooms, Set<String> occupiedRooms, Set<String> devices) {}

    private final MongoTemplate mongoTemplate;

    public UtilityUsageAggregator(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    /** Theo từng phòng; phòng/tầng/số người lấy từ bản ghi đầu tiên trong khoảng như cách tính cũ. */
    public List<RoomUsage> byRoom(Kind kind, Document filter) {
        List<Document> pipeline = List.of(
                new Document("$match", filter),
                new Document("$match", new Document("room.roomCode", new Document("$ne", null))),
                new Document("$sort", new Document("recordedAt", 1)),
                new Document("$group", new Document("_id", new Document("$toUpper", "$room.roomCode"))
                        .append("buildingCode", new Document("$first", "$room.buildingCode"))
                        .append("floor", new Document("$first", "$room.floor"))
                        .append("occupantsCount", new Document("$first", "$room.occupantsCount"))
                        .append("hasData", new Document("$max", hasMetrics()))
                        .append("consumption", new Document("$sum", new Document("$ifNull", args("$" + kind.consumption, 0))))
                        // Chỉ số đầu: số đầu kỳ dương của bản ghi sớm nhất ($min bỏ qua null, so sánh theo "at" trước).
                        .append("start", new Document("$min", new Document("$cond", args(
                                new Document("$gt", args("$" + kind.start, 0)),
                                new Document("at", "$recordedAt").append("value", "$" + kind.start),
                                null))))
                        .append("end", new Document("$max", "$" + kind.end))
                        .append("lastReportedAt", new Document("$max", "$recordedAt"))
                        // Ghi chú của bản ghi bất thường muộn nhất.
                        .append("anomaly", new Document("$max", new Document("$cond", args(
                                anomalous(),
                                new Document("at", "$recordedAt").append("note", "$aiLabel.note"),
                                null))))),
                new Document("$sort", new Document("_id", 1)));
        List<RoomUsage> rooms = new ArrayList<>();
        for (Document row : aggregate(kind, pipeline)) {
            Document anomaly = row.get("anomaly", Document.class);
            rooms.add(new RoomUsage(
                    row.getString("_id"),
                    row.getString("buildingCode"),
                    number(row.get("floor")).intValue(),
                    number(row.get("occupantsCount")).intValue(),
                    number(row.get("hasData")).intValue() == 1,
                    number(row.get("consumption")).doubleValue(),
                    number(field(row, "start", "value")).doubleValue(),
                    number(row.get("end")).doubleValue(),
                    instant(row.get("lastReportedAt")),
                    anomaly == null ? null : String.valueOf(anomaly.get("note"))));
        }
        return rooms;
    }

    /** Sản lượng theo tháng (giờ Việt Nam): tháng → [tổng sản lượng, số bản ghi có số đo]. */
    public Map<Integer, double[]> byMonth(Kind kind, Document filter) {
        List<Document> pipeline = List.of(
                new Document("$match", filter),
                new Document("$group", new Document("_id",
                        new Document("$month", new Document("date", "$recordedAt").append("timezone", TIME_ZONE)))
                        .append("consumption", new Document("$sum", new Document("$ifNull", args("$" + kind.consumption, 0))))
                        .append("records", new Document("$sum", hasMetrics()))));
        Map<Integer, double[]> months = new TreeMap<>();
        for (Document row : aggregate(kind, pipeline)) {
            months.put(number(row.get("_id")).intValue(),
                    new double[] {number(row.get("consumption")).doubleValue(), number(row.get("records")).doubleValue()});
        }
        return months;
    }

    /** Tổng của cả khoảng lọc. */
    public Totals totals(Kind kind, Document filter) {
        List<Document> pipeline = List.of(
                new Document("$match", filter),
                new Document("$group", new Document("_id", null)
                        .append("consumption", new Document("$sum", new Document("$ifNull", args("$" + kind.consumption, 0))))
                        .append("anomalies", new Document("$sum", new Document("$cond", args(anomalous(), 1, 0))))
                        .append("rooms", new Document("$addToSet", "$room.roomCode"))
                        .append("occupiedRooms", new Document("$addToSet", new Document("$cond", args(
                                new Document("$gt", args("$room.occupantsCount", 0)), "$room.roomCode", null))))
                        .append("devices", new Document("$addToSet", "$deviceId"))));
        List<Document> rows = aggregate(kind, pipeline);
        if (rows.isEmpty()) return new Totals(0.0, 0, Set.of(), Set.of(), Set.of());
        Document row = rows.getFirst();
        return new Totals(
                number(row.get("consumption")).doubleValue(),
                number(row.get("anomalies")).longValue(),
                strings(row.get("rooms")),
                strings(row.get("occupiedRooms")),
                strings(row.get("devices")));
    }

    private List<Document> aggregate(Kind kind, List<Document> pipeline) {
        return mongoTemplate.getCollection(kind.collection).aggregate(pipeline).allowDiskUse(true).into(new ArrayList<>());
    }

    /** 1 nếu bản ghi có metrics (giống điều kiện {@code getMetrics() != null} trước đây), ngược lại 0. */
    private static Document hasMetrics() {
        return new Document("$cond", args(new Document("$ne", args(new Document("$ifNull", args("$metrics", null)), null)), 1, 0));
    }

    /** Bất thường: có aiLabel và trạng thái khác NORMAL (không phân biệt hoa thường). */
    private static Document anomalous() {
        return new Document("$and", args(
                new Document("$ne", args(new Document("$ifNull", args("$aiLabel", null)), null)),
                new Document("$ne", args(new Document("$toUpper", new Document("$ifNull", args("$aiLabel.status", ""))), "NORMAL"))));
    }

    /** Danh sách tham số của biểu thức aggregation; khác List.of, cho phép phần tử null. */
    private static List<Object> args(Object... values) {
        return Arrays.asList(values);
    }

    private static Object field(Document row, String key, String inner) {
        Document value = row.get(key, Document.class);
        return value == null ? null : value.get(inner);
    }

    private static Number number(Object value) {
        return value instanceof Number n ? n : 0;
    }

    private static Instant instant(Object value) {
        return value instanceof Date date ? date.toInstant() : null;
    }

    private static Set<String> strings(Object value) {
        Set<String> result = new HashSet<>();
        if (value instanceof List<?> list) {
            for (Object item : list) if (item != null) result.add(item.toString());
        }
        return result;
    }
}
