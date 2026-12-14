package com.waypoint.dto.myhr;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Pattern;

public record UpdateAdminProfileRequest(
        @NotBlank @Size(max = 160) String adminName,
        @NotBlank @Size(max = 200) String organizationName,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9_-]{0,39}", message = "Enter a valid organization code")
        String organizationCode,
        @NotBlank @Email String organizationEmail) {
}
