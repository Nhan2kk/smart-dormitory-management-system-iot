package fit.se.smartdormitorymanagementsystemiot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fit.se.smartdormitorymanagementsystemiot.models.HourlyTelemetryDocument;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** BUG-009: sụt áp dưới ngưỡng 190V cho điểm rủi ro 0,75 (mức WARNING) và vẫn kích hoạt sự cố. */
class IotRiskRuleEngineServiceTest {
    @Test
    void voltageDropScoresPointSevenFive() {
        IotRiskRuleEngineService engine = new IotRiskRuleEngineService();
        ReflectionTestUtils.setField(engine, "voltageMinDrop", 190.0);
        ReflectionTestUtils.setField(engine, "voltageMaxSpike", 242.0);
        ReflectionTestUtils.setField(engine, "powerOverloadDanger", 2200.0);
        ReflectionTestUtils.setField(engine, "powerOverloadWarning", 2000.0);

        HourlyTelemetryDocument.ElectricityReadingData elec = new HourlyTelemetryDocument.ElectricityReadingData();
        elec.setMinVoltageV(189.0);
        elec.setAvgVoltageV(200.0);
        elec.setPeakPowerW(500.0);
        HourlyTelemetryDocument telemetry = new HourlyTelemetryDocument();
        telemetry.setElectricity(elec);

        var result = engine.evaluate(telemetry);

        assertEquals("VOLTAGE_DROP", result.getIncidentType());
        assertEquals("WARNING", result.getSeverity());
        assertEquals(0.75, result.getRuleRisk(), 1e-9);
        assertTrue(result.isTriggered());
    }
}
