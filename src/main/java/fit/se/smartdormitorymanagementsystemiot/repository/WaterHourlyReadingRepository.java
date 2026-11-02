package fit.se.smartdormitorymanagementsystemiot.repository;

import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.stereotype.Repository;

@Repository
public interface WaterHourlyReadingRepository extends MongoRepository<WaterHourlyReading, String> {
    List<WaterHourlyReading> findByRoom_RoomIdOrderByRecordedAtDesc(String roomId);
    List<WaterHourlyReading> findByRoom_RoomCodeOrderByRecordedAtDesc(String roomCode);
    /** 24 giờ gần nhất của một phòng (không nạp toàn bộ lịch sử). */
    List<WaterHourlyReading> findTop24ByRoom_RoomCodeOrderByRecordedAtDesc(String roomCode);
    @Query(value = "{ 'room.roomCode': ?0, 'recordedAt': { '$gte': ?1, '$lt': ?2 } }",
            sort = "{ 'recordedAt': 1 }")
    List<WaterHourlyReading> findMonthlyReadings(
            String roomCode, Instant from, Instant to);
    Optional<WaterHourlyReading> findFirstByRoom_RoomIdOrderByRecordedAtDesc(String roomId);
    Optional<WaterHourlyReading> findFirstByRoom_RoomCodeOrderByRecordedAtDesc(String roomCode);

    /** Bản ghi gần nhất trước một mốc: chỉ số đầu kỳ khi chốt (bản ghi cuối của kỳ trước). */
    Optional<WaterHourlyReading> findFirstByRoom_RoomCodeAndRecordedAtLessThanOrderByRecordedAtDesc(
            String roomCode, Instant before);
    List<WaterHourlyReading> findByRoom_BuildingCodeAndRecordedAtBetween(String buildingCode, Instant from, Instant to);
}
