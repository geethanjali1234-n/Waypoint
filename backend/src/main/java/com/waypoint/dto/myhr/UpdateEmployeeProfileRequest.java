package com.waypoint.dto.myhr;

import com.waypoint.enums.EmploymentType;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/**
 * Company Admin edit of an employee's Profile Summary. A null field is left unchanged, so an older record with a
 * missing or differently formatted value can still have its other fields corrected.
 */
public record UpdateEmployeeProfileRequest(
        @Email(message = "Enter a valid personal email address")
        @Pattern(regexp = "^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$", message = "Enter a valid personal email address")
        @Size(max = 254) String personalEmail,
        @Pattern(regexp = EmployeeProfileFields.PHONE_NUMBER, message = "Enter exactly 10 digits after the country code")
        String phoneNumber,
        EmploymentType employmentType,
        LocalDate startDate,
        @Pattern(regexp = "^.*\\S.*$", message = "Street Address is required") @Size(max = 200) String streetAddress,
        @Pattern(regexp = EmployeeProfileFields.PLACE_NAME, message = "City may contain letters and spaces only")
        @Size(max = 100) String city,
        @Pattern(regexp = EmployeeProfileFields.PLACE_NAME, message = "State may contain letters and spaces only")
        @Size(max = 100) String state,
        @Pattern(regexp = EmployeeProfileFields.POSTAL_CODE, message = "Enter a valid 5-digit ZIP code or 6-digit PIN code")
        String zipCode) {
}
