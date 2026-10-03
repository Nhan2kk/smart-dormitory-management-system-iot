package fit.se.smartdormitorymanagementsystemiot.repository;

import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.stereotype.Repository;

@Repository
public interface HourlyTelemetryRepository extends MongoRepository<HourlyTelemetryDocument, String> {

    List<HourlyTelemetryDocument> findByRoomCodeOrderByTimestampDesc(String roomCode, Pageable pageable);

    List<HourlyTelemetryDocument> findByDeviceIdAndTimestampLessThanOrderByTimestampDesc(
            String deviceId, Instant timestamp, Pageable pageable);

    long countByDataSource(String dataSource);

    List<HourlyTelemetryDocument> findByRoomCodeAndTimestampBetweenOrderByTimestampAsc(
            String roomCode, Instant start, Instant end);

    @Query("{ 'riskProcessing.attemptCount': { $lt: 5 }, $or: [ " +
            "{ 'riskProcessing.status': { $in: ['PENDING', 'RETRY'] }, $or: [ " +
            "{ 'riskProcessing.nextAttemptAt': null }, { 'riskProcessing.nextAttemptAt': { $lte: ?0 } } ] }, " +
            "{ 'riskProcessing.status': 'PROCESSING', 'riskProcessing.lockedAt': { $lte: ?1 } } ] }")
    List<HourlyTelemetryDocument> findPendingRiskEvaluations(Instant now, Instant staleLockBefore, Pageable pageable);

    Optional<HourlyTelemetryDocument> findByDeviceIdAndHourKey(String deviceId, String hourKey);

    Optional<HourlyTelemetryDocument> findFirstByRoomCodeOrderByTimestampDesc(String roomCode);

    Optional<HourlyTelemetryDocument> findFirstByDeviceIdOrderByTimestampDesc(String deviceId);

    long countByRoomCode(String roomCode);
}
