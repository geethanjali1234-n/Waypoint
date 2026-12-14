package com.waypoint.controller;

import com.waypoint.common.ApiResponse;
import com.waypoint.dto.auth.OrganizationRegistrationRequest;
import com.waypoint.dto.auth.OrganizationRegistrationResponse;
import com.waypoint.dto.auth.OrganizationRegistrationStartResponse;
import com.waypoint.dto.auth.OrganizationRegistrationVerificationRequest;
import com.waypoint.exception.ForbiddenException;
import com.waypoint.security.CurrentUserResolver;
import com.waypoint.security.WaypointAdminAuthenticatedUserService;
import com.waypoint.service.OrganizationRegistrationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/waypoint-admin/organization-registration")
@RequiredArgsConstructor
public class WaypointAdminRegistrationController {
    private final OrganizationRegistrationService organizationRegistrationService;
    private final CurrentUserResolver currentUserResolver;
    private final WaypointAdminAuthenticatedUserService admins;

    private void requireAdmin(HttpServletRequest request) {
        if (admins.require(currentUserResolver.resolveUserId(request)).mustChangePassword()) {
            throw new ForbiddenException("Change your password before creating an organization");
        }
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<OrganizationRegistrationStartResponse>> startOrganizationRegistration(
            HttpServletRequest actor, @Valid @RequestBody OrganizationRegistrationRequest request) {
        requireAdmin(actor);
        var response = organizationRegistrationService.start(request);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new ApiResponse<>(true, "Verification code sent", response));
    }

    /** Same registration with an optional organization logo ("request" JSON part + "logo" file). */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<OrganizationRegistrationStartResponse>> startOrganizationRegistrationWithLogo(
            HttpServletRequest actor, @Valid @RequestPart("request") OrganizationRegistrationRequest request,
            @RequestPart(value = "logo", required = false) MultipartFile logo) {
        requireAdmin(actor);
        var response = organizationRegistrationService.start(request, logo);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new ApiResponse<>(true, "Verification code sent", response));
    }

    @PostMapping("/resend/{registrationId}")
    public ResponseEntity<ApiResponse<OrganizationRegistrationStartResponse>> resendOrganizationRegistrationOtp(
            HttpServletRequest actor, @PathVariable String registrationId) {
        requireAdmin(actor);
        var response = organizationRegistrationService.resend(registrationId);
        return ResponseEntity.ok(new ApiResponse<>(true, "Verification code sent", response));
    }

    @PostMapping("/verify")
    public ResponseEntity<ApiResponse<OrganizationRegistrationResponse>> completeOrganizationRegistration(
            HttpServletRequest actor, @Valid @RequestBody OrganizationRegistrationVerificationRequest request) {
        requireAdmin(actor);
        var response = organizationRegistrationService.complete(request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new ApiResponse<>(true, "Organization account created", response));
    }
}
