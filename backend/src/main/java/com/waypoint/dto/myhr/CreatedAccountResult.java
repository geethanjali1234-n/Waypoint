package com.waypoint.dto.myhr;

import com.waypoint.enums.LoginEmailResult;
import com.waypoint.enums.UserRole;

/**
 * Response for HR/Employee account creation. It never carries the temporary
 * password; that goes only to the new user's email. {@code emailDelivered} is
 * false when the account exists but the welcome email is not known to have been sent;
 * {@code loginEmailResult} tells a failure from an unconfirmed send.
 */
public record CreatedAccountResult(
        String userId,
        String employeeProfileId,
        String loginId,
        String employeeId,
        String email,
        UserRole role,
        String organizationId,
        boolean mustChangePassword,
        boolean emailDelivered,
        LoginEmailResult loginEmailResult) {

    public CreatedAccountResult(String userId, String employeeProfileId, String loginId, String employeeId, String email,
            UserRole role, String organizationId, boolean mustChangePassword, LoginEmailResult loginEmailResult) {
        this(userId, employeeProfileId, loginId, employeeId, email, role, organizationId, mustChangePassword,
                loginEmailResult == LoginEmailResult.SENT, loginEmailResult);
    }
}
