package fit.se.smartdormitorymanagementsystemiot;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record IotTestRequest(
        @NotBlank(message = "Mã thiết bị không được để trống")
        @Size(max = 100, message = "Mã thiết bị không được vượt quá 100 ký tự")
        String deviceId,

        @NotBlank(message = "Nội dung kiểm tra không được để trống")
        @Size(max = 500, message = "Nội dung kiểm tra không được vượt quá 500 ký tự")
        String message) {
}
