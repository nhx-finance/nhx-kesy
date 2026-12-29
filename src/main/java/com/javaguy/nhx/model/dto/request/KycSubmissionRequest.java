package com.javaguy.nhx.model.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Past;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDate;

@Data
public class KycSubmissionRequest {
    @NotBlank(message = "fullName is required")
    @Size(min = 2, max = 200, message = "fullName must be between 2 and 200 characters")
    private String fullName;

    @NotNull(message = "dob is required")
    @Past(message = "dob must be in the past")
    private LocalDate dob;

    @NotBlank(message = "documentType is required")
    private String documentType;

    @NotBlank(message = "documentNumber is required")
    @Size(min = 3, max = 64, message = "documentNumber must be between 3 and 64 characters")
    @Pattern(regexp = "^[A-Za-z0-9 -]+$", message = "documentNumber may contain only letters, digits, spaces, and hyphens")
    private String documentNumber;
}
