package fit.se.smartdormitorymanagementsystemiot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import fit.se.smartdormitorymanagementsystemiot.repository.ElectricityHourlyReadingRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.HourlyTelemetryRepository;
import fit.se.smartdormitorymanagementsystemiot.repository.WaterHourlyReadingRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class RoomTelemetrySimulationServiceTest {
    private final HourlyTelemetryRepository hourlyRepository = mock(HourlyTelemetryRepository.class);
    private final TelemetryRiskEvaluator riskEvaluator = mock(TelemetryRiskEvaluator.class);
    private final RoomOccupancyClient occupancyClient = mock(RoomOccupancyClient.class);
    private RoomTelemetrySimulationService service;
    private Instant currentHour;

    @BeforeEach
    void setUp() {
        service = new RoomTelemetrySimulationService(
                mock(ElectricityHourlyReadingRepository.class),
                mock(WaterHourlyReadingRepository.class),
                hourlyRepository,
                riskEvaluator,
                occupancyClient,
                mock(TelemetryUpdateNotifier.class));
        ReflectionTestUtils.setField(service, "maxCatchUpHours", 48);
        ReflectionTestUtils.setField(service, "demoLeakRoom", "");
        ReflectionTestUtils.setField(service, "demoLeakDates", "");
        currentHour = Instant.now().truncatedTo(ChronoUnit.HOURS);
        when(hourlyRepository.existsById(anyString())).thenReturn(false);
        when(occupancyClient.fetch()).thenReturn(new RoomOccupancyClient.Snapshot(Instant.now(), List.of(
                new RoomOccupancyClient.RoomEntry("B205", 8, "ACTIVE", 4, false))));
    }

    private static HourlyTelemetryDocument lastRecord(Instant timestamp, double endKwh, double endM3) {
        return HourlyTelemetryDocument.builder()
                .deviceId("SIM_B205")
                .timestamp(timestamp)
                .electricity(HourlyTelemetryDocument.ElectricityReadingData.builder().endKwh(endKwh).build())
                .water(HourlyTelemetryDocument.WaterReadingData.builder().endM3(endM3).build())
                .build();
    }

    private List<HourlyTelemetryDocument> savedDocuments(int expected) {
        ArgumentCaptor<HourlyTelemetryDocument> captor = ArgumentCaptor.forClass(HourlyTelemetryDocument.class);
        verify(hourlyRepository, times(expected)).save(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void backfillsMissingHoursContinuingTheMeterWithoutRetroactiveAlerts() {
        Instant last = currentHour.minus(6, ChronoUnit.HOURS);
        when(hourlyRepository.findFirstByDeviceIdOrderByTimestampDesc("SIM_B205"))
                .thenReturn(Optional.of(lastRecord(last, 152.445, 16.3626)));

        service.generateScheduledHourlyTelemetry();

        List<HourlyTelemetryDocument> saved = savedDocuments(6);
        double meter = 152.445;
        for (int i = 0; i < saved.size(); i++) {
            HourlyTelemetryDocument document = saved.get(i);
            assertEquals(last.plus(i + 1L, ChronoUnit.HOURS), document.getTimestamp());
            assertEquals(meter, document.getElectricity().getStartKwh(), 1e-9, "công tơ phải nối tiếp");
            meter = document.getElectricity().getEndKwh();
            boolean backfill = i < saved.size() - 1;
            assertEquals(backfill, document.getIsBackfill());
            assertEquals(backfill ? "PROCESSED" : "PENDING", document.getRiskProcessing().getStatus());
        }
        assertEquals(16.3626, saved.get(0).getWater().getStartM3(), 1e-9);
        // Chỉ giờ hiện tại được chấm rủi ro/cảnh báo.
        verify(riskEvaluator, times(1)).evaluateTelemetryRisk(any());
    }

    @Test
    void roomWithoutHistoryOnlyGetsTheCurrentHour() {
        when(hourlyRepository.findFirstByDeviceIdOrderByTimestampDesc("SIM_B205")).thenReturn(Optional.empty());

        service.generateScheduledHourlyTelemetry();

        List<HourlyTelemetryDocument> saved = savedDocuments(1);
        assertEquals(currentHour, saved.get(0).getTimestamp());
        assertFalse(saved.get(0).getIsBackfill());
    }

    @Test
    void upToDateRoomIsLeftUntouchedAndCatchUpIsCapped() {
        when(hourlyRepository.findFirstByDeviceIdOrderByTimestampDesc("SIM_B205"))
                .thenReturn(Optional.of(lastRecord(currentHour, 1, 1)));
        service.generateScheduledHourlyTelemetry();
        verify(hourlyRepository, never()).save(any());

        ReflectionTestUtils.setField(service, "maxCatchUpHours", 3);
        when(hourlyRepository.findFirstByDeviceIdOrderByTimestampDesc("SIM_B205"))
                .thenReturn(Optional.of(lastRecord(currentHour.minus(100, ChronoUnit.HOURS), 1, 1)));
        service.generateScheduledHourlyTelemetry();
        List<HourlyTelemetryDocument> saved = savedDocuments(3);
        assertTrue(saved.get(0).getTimestamp().equals(currentHour.minus(2, ChronoUnit.HOURS)));
    }
}
