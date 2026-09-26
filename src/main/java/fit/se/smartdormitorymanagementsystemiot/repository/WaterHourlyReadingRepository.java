package fit.se.smartdormitorymanagementsystemiot.repository;

import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface WaterHourlyReadingRepository extends MongoRepository<WaterHourlyReading, String> {
    List<WaterHourlyReading> findByRoom_RoomIdOrderByRecordedAtDesc(String roomId);
    List<WaterHourlyReading> findByRoom_RoomCodeOrderByRecordedAtDesc(String roomCode);
    List<WaterHourlyReading> findByRoom_RoomCodeAndRecordedAtGreaterThanEqualAndRecordedAtLessThanOrderByRecordedAtAsc(
            String roomCode, Instant from, Instant to);
    Optional<WaterHourlyReading> findFirstByRoom_RoomIdOrderByRecordedAtDesc(String roomId);
    Optional<WaterHourlyReading> findFirstByRoom_RoomCodeOrderByRecordedAtDesc(String roomCode);
    List<WaterHourlyReading> findByRoom_BuildingCodeAndRecordedAtBetween(String buildingCode, Instant from, Instant to);
}
