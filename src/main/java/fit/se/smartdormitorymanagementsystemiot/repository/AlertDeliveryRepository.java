package fit.se.smartdormitorymanagementsystemiot.repository;

import fit.se.smartdormitorymanagementsystemiot.models.AlertDeliveryDocument;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.stereotype.Repository;

@Repository
public interface AlertDeliveryRepository extends MongoRepository<AlertDeliveryDocument, String> {

    Optional<AlertDeliveryDocument> findByEventId(String eventId);

    @Query("{ 'delivery.status': { $in: ['PENDING', 'RETRY'] }, 'delivery.nextAttemptAt': { $lte: ?0 } }")
    List<AlertDeliveryDocument> findPendingDeliveries(Instant now, Pageable pageable);

    List<AlertDeliveryDocument> findByRoomCodeOrderByDetection_DetectedAtDesc(String roomCode, Pageable pageable);

    long countByDelivery_Status(String status);
}
