package com.waypoint.dto.myhr;

import com.waypoint.enums.EmploymentType;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDate;

@Data
public class EmployeeProfileFields {
    @NotBlank @Size(max = 100) @Pattern(regexp = "^[\\p{L}\\p{M}]+(?: [\\p{L}\\p{M}]+)*$", message = "First name may contain letters and spaces only") private String firstName;
    @NotBlank @Size(max = 100) @Pattern(regexp = "^[\\p{L}\\p{M}]+(?: [\\p{L}\\p{M}]+)*$", message = "Last name may contain letters and spaces only") private String lastName;
    @NotBlank @Email @Size(max = 254) private String personalEmail;
    @Email private String workEmail;
    // Calling codes from the country picker are prefix-free. Match them separately
    // so an extra local digit cannot be interpreted as part of the calling code.
    private static final String CALLING_CODE = "(?:1|7|20|27|3[0-469]|4[013-9]|5[1-8]|6[0-6]|8[1246]|9[0-58]"
            + "|21[1-368]|22[0-9]|23[0-9]|24[0-9]|25[0-8]|26[0-9]|29[017-9]"
            + "|35[0-9]|37[0-8]|38[0-35-79]|42[013]|50[0-9]|59[0-9]|67[02-9]|68[0-35-9]|69[0-2]"
            + "|85[02356]|88[06]|96[0-8]|97[0-7]|99[2-68])";

    // Shared with UpdateEmployeeProfileRequest so account creation and later edits accept the same values.
    static final String PHONE_NUMBER = "^\\+" + CALLING_CODE + "[0-9]{10}$";
    static final String PLACE_NAME = "^[\\p{L}\\p{M}]+(?: [\\p{L}\\p{M}]+)*$";
    static final String POSTAL_CODE = "^(?:\\d{5}|[1-9]\\d{5})$";

    @NotBlank
    @Pattern(regexp = PHONE_NUMBER,
            message = "Enter exactly 10 digits after the country code")
    private String phoneNumber;
    @NotBlank @Size(max = 120) private String designation;
    @NotNull private EmploymentType employmentType;
    @NotNull private LocalDate startDate;
    @NotBlank @Size(max = 100) @Pattern(regexp = PLACE_NAME, message = "State may contain letters and spaces only") private String state;
    @NotBlank @Size(max = 100) @Pattern(regexp = PLACE_NAME, message = "City may contain letters and spaces only") private String city;
    @NotBlank @Size(max = 200) private String streetAddress;
    @NotBlank @Pattern(regexp = POSTAL_CODE, message = "Enter a valid 5-digit ZIP code or 6-digit PIN code") private String zipCode;
}
