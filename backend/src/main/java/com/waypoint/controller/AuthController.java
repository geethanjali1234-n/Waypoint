package com.waypoint.controller;

import com.waypoint.common.ApiResponse;
import com.waypoint.dto.auth.ChangePasswordRequest;
import com.waypoint.dto.auth.AccountEmailChangeRequestedResponse;
import com.waypoint.dto.auth.ChangeAccountEmailRequest;
import com.waypoint.dto.auth.ConfirmAccountEmailChangeRequest;
import com.waypoint.dto.auth.JobSeekerRegistrationRequest;
import com.waypoint.dto.auth.JobSeekerRegistrationResponse;
import com.waypoint.dto.auth.EmployerRegistrationRequest;
import com.waypoint.dto.auth.EmployerRegistrationResponse;
import com.waypoint.dto.auth.ForgotPasswordRequest;
import com.waypoint.dto.auth.LoginRequest;
import com.waypoint.dto.auth.LoginResponse;
import com.waypoint.dto.auth.ResetPasswordRequest;
import com.waypoint.dto.auth.VerifyOtpRequest;
import com.waypoint.dto.auth.VerifyOtpResponse;
import com.waypoint.dto.auth.VerifyResetOtpRequest;
import com.waypoint.security.CurrentUserResolver;
import com.waypoint.service.AccountEmailChangeService;
import com.waypoint.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final CurrentUserResolver currentUserResolver;
    private final AccountEmailChangeService accountEmailChangeService;

    @PostMapping("/register/employer")
    public ResponseEntity<ApiResponse<EmployerRegistrationResponse>> registerEmployer(
            @Valid @RequestBody EmployerRegistrationRequest request) {

        EmployerRegistrationResponse response = authService.registerEmployer(request);

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new ApiResponse<>(true, "Employer registered successfully", response));
    }

    @PostMapping("/register/job-seeker")
    public ResponseEntity<ApiResponse<JobSeekerRegistrationResponse>> registerJobSeeker(
            @Valid @RequestBody JobSeekerRegistrationRequest request) {

        JobSeekerRegistrationResponse response = authService.registerJobSeeker(request);

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new ApiResponse<>(true, "Job Seeker registered successfully", response));
    }

    @PostMapping("/verify-otp")
    public ResponseEntity<ApiResponse<VerifyOtpResponse>> verifyOtp(
            @Valid @RequestBody VerifyOtpRequest request) {

        VerifyOtpResponse response = authService.verifyOtp(request);

        return ResponseEntity.ok(new ApiResponse<>(true, "Email verified successfully", response));
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<LoginResponse>> login(@Valid @RequestBody LoginRequest request) {

        LoginResponse response = authService.login(request);

        return ResponseEntity.ok(new ApiResponse<>(true, "Login successful", response));
    }

    @PostMapping("/forgot-password")
    public ResponseEntity<ApiResponse<Void>> forgotPassword(@Valid @RequestBody ForgotPasswordRequest request) {
        authService.forgotPassword(request);
        return ResponseEntity.ok(new ApiResponse<>(true,
                "If an account exists for that email, a reset code has been sent.", null));
    }

    @PostMapping("/verify-reset-otp")
    public ResponseEntity<ApiResponse<Void>> verifyResetOtp(@Valid @RequestBody VerifyResetOtpRequest request) {
        authService.verifyResetOtp(request);
        return ResponseEntity.ok(new ApiResponse<>(true, "Reset code verified successfully", null));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<ApiResponse<Void>> resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        authService.resetPassword(request);
        return ResponseEntity.ok(new ApiResponse<>(true, "Password reset successfully", null));
    }

    @PatchMapping("/change-password")
    public ResponseEntity<ApiResponse<Void>> changePassword(
            HttpServletRequest request,
            @Valid @RequestBody ChangePasswordRequest changePasswordRequest) {

        String userId = currentUserResolver.resolveUserId(request);
        authService.changePassword(userId, changePasswordRequest);

        return ResponseEntity.ok(new ApiResponse<>(true, "Password changed successfully", null));
    }

    /**
     * Retired. The login email used to change here immediately, without proving control of the new address. It now takes
     * a request and a confirmation, below. This route must keep refusing so it can never bypass the verification.
     */
    @PatchMapping("/change-email")
    public ResponseEntity<ApiResponse<Void>> changeEmailRetired() {
        return ResponseEntity.status(HttpStatus.GONE).body(new ApiResponse<>(false,
                "This way of changing the account email has been retired. Reload the page and use Change account email again.", null));
    }

    @PostMapping("/change-email/request")
    public ResponseEntity<ApiResponse<AccountEmailChangeRequestedResponse>> requestEmailChange(
            HttpServletRequest request,
            @Valid @RequestBody ChangeAccountEmailRequest changeEmailRequest) {

        String userId = currentUserResolver.resolveUserId(request);
        AccountEmailChangeRequestedResponse response = accountEmailChangeService.requestChange(userId, changeEmailRequest);
        return ResponseEntity.ok(new ApiResponse<>(true, "A verification code was sent to the new email address", response));
    }

    @PostMapping("/change-email/confirm")
    public ResponseEntity<ApiResponse<LoginResponse>> confirmEmailChange(
            HttpServletRequest request,
            @Valid @RequestBody ConfirmAccountEmailChangeRequest confirmRequest) {

        String userId = currentUserResolver.resolveUserId(request);
        LoginResponse response = accountEmailChangeService.confirmChange(userId, confirmRequest);
        return ResponseEntity.ok(new ApiResponse<>(true, "Account email changed successfully", response));
    }

    @PatchMapping("/first-login/change-password")
    public ResponseEntity<ApiResponse<Void>> changeFirstLoginPassword(
            HttpServletRequest request,
            @Valid @RequestBody ChangePasswordRequest changePasswordRequest) {

        String userId = currentUserResolver.resolveUserId(request);
        authService.changeFirstLoginPassword(userId, changePasswordRequest);

        return ResponseEntity.ok(new ApiResponse<>(true, "First-login password changed successfully", null));
    }
}
