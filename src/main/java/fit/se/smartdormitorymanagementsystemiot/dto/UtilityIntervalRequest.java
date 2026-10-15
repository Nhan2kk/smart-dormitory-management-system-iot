package fit.se.smartdormitorymanagementsystemiot.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;

/** Readings stamped at interval end are selected using (from, to]. */
public record UtilityIntervalRequest(
    @NotBlank String roomCode, @NotNull Instant from, @NotNull Instant to) {}
