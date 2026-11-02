package fit.se.smartdormitorymanagementsystemiot.service;

import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import fit.se.smartdormitorymanagementsystemiot.repository.HourlyTelemetryRepository;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class TelemetryProcessingWorker {

    private final HourlyTelemetryRepository hourlyTelemetryRepository;
    private final TelemetryRiskEvaluator telemetryRiskEvaluator;

    /**
     * Crash-recovery worker: finds any telemetry documents left in PENDING state
     * and executes risk evaluation.
     */
    @Scheduled(fixedDelay = 10000)
    public void processPendingTelemetries() {
        List<HourlyTelemetryDocument> pendingList = hourlyTelemetryRepository
                .findPendingRiskEvaluations(
                        Instant.now(),
                        Instant.now().minusSeconds(300),
                        PageRequest.of(0, 50));

        if (!pendingList.isEmpty()) {
            log.info("Processing {} pending telemetries for risk evaluation", pendingList.size());
            for (HourlyTelemetryDocument doc : pendingList) {
                telemetryRiskEvaluator.evaluateTelemetryRisk(doc);
            }
        }
    }
}
