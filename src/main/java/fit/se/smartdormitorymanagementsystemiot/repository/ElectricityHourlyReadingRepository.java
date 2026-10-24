package fit.se.smartdormitorymanagementsystemiot.repository;

import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.stereotype.Repository;

@Repository
public interface ElectricityHourlyReadingRepository extends MongoRepository<ElectricityHourlyReading, String> {
    List<ElectricityHourlyReading> findByRoom_RoomIdOrderByRecordedAtDesc(String roomId);
    List<ElectricityHourlyReading> findByRoom_RoomCodeOrderByRecordedAtDesc(String roomCode);
    /** 24 giờ gần nhất của một phòng (không nạp toàn bộ lịch sử). */
    List<ElectricityHourlyReading> findTop24ByRoom_RoomCodeOrderByRecordedAtDesc(String roomCode);
    @Query(value = "{ 'room.roomCode': ?0, 'recordedAt': { '$gte': ?1, '$lt': ?2 } }",
            sort = "{ 'recordedAt': 1 }")
    List<ElectricityHourlyReading> findMonthlyReadings(
            String roomCode, Instant from, Instant to);
    Optional<ElectricityHourlyReading> findFirstByRoom_RoomIdOrderByRecordedAtDesc(String roomId);
    Optional<ElectricityHourlyReading> findFirstByRoom_RoomCodeOrderByRecordedAtDesc(String roomCode);
    List<ElectricityHourlyReading> findByRoom_BuildingCodeAndRecordedAtBetween(String buildingCode, Instant from, Instant to);
}
