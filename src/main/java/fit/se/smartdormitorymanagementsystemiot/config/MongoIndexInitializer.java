package fit.se.smartdormitorymanagementsystemiot.config;

import fit.se.smartdormitorymanagementsystemiot.models.AlertDeliveryDocument;
import fit.se.smartdormitorymanagementsystemiot.models.ElectricityHourlyReading;
import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import fit.se.smartdormitorymanagementsystemiot.models.WaterHourlyReading;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.MongoPersistentEntityIndexResolver;
import org.springframework.stereotype.Component;

/**
 * Tạo các index khai báo bằng {@code @Indexed} / {@code @CompoundIndex} trên model. Spring Data
 * MongoDB mặc định KHÔNG tự tạo index, nên trước đây các collection số đo chỉ có index {@code _id} và
 * mọi truy vấn theo thời gian/phòng đều quét toàn bộ. Tạo index là thao tác idempotent: index đã có
 * thì MongoDB bỏ qua. Lỗi tạo index chỉ ghi log, không chặn dịch vụ khởi động.
 */
@Component
public class MongoIndexInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger(MongoIndexInitializer.class);
    private static final List<Class<?>> DOCUMENTS = List.of(
            ElectricityHourlyReading.class,
            WaterHourlyReading.class,
            HourlyTelemetryDocument.class,
            AlertDeliveryDocument.class);

    private final MongoTemplate mongoTemplate;

    public MongoIndexInitializer(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void createDeclaredIndexes() {
        var resolver = new MongoPersistentEntityIndexResolver(mongoTemplate.getConverter().getMappingContext());
        for (Class<?> type : DOCUMENTS) {
            var entity = mongoTemplate.getConverter().getMappingContext().getRequiredPersistentEntity(type);
            var indexes = mongoTemplate.indexOps(type);
            for (var holder : resolver.resolveIndexForEntity(entity)) {
                try {
                    indexes.createIndex(holder.getIndexDefinition());
                } catch (RuntimeException exception) {
                    LOGGER.warn("Không tạo được index {} cho {}: {}",
                            holder.getIndexKeys(), entity.getCollection(), exception.getMessage());
                }
            }
        }
        LOGGER.info("Đã kiểm tra index MongoDB cho {} collection", DOCUMENTS.size());
    }
}
