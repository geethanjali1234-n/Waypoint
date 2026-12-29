package com.waypoint.dto.myhr;

import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.EmploymentType;

import java.time.LocalDate;

public record EmployeeSummaryResponse(
        String userId,
        String employeeId,
        String name,
        String personType,
        String workEmail,
        String personalEmail,
        String designation,
        EmploymentType employmentType,
        LocalDate startDate,
        String reportingManagerName,
        AccountStatus accountStatus,
        LoginEmailStatus loginEmail) {

    /** Without the sign-in email status, for callers that only need the directory details. */
    public EmployeeSummaryResponse(String userId, String employeeId, String name, String personType, String workEmail,
            String personalEmail, String designation, EmploymentType employmentType, LocalDate startDate,
            String reportingManagerName, AccountStatus accountStatus) {
        this(userId, employeeId, name, personType, workEmail, personalEmail, designation, employmentType, startDate,
                reportingManagerName, accountStatus, null);
    }
}
