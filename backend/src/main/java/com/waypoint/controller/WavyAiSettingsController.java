package com.waypoint.controller;

import com.waypoint.common.ApiResponse;
import com.waypoint.dto.myhr.ExternalProcessingApprovalRequests;
import com.waypoint.dto.myhr.ExternalProcessingApprovalResponse;
import com.waypoint.dto.myhr.WavyAiStatusResponse;
import com.waypoint.enums.UserRole;
import com.waypoint.security.MyHrActorResolver;
import com.waypoint.service.ExternalProcessingApprovalService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

/**
 * COMPANY_ADMIN Wavy AI status and organizational opt-out. There is no activation step: Wavy is available wherever
 * external processing is authorized centrally (see {@link com.waypoint.service.ExternalRecordProcessingAuthorization}).
 * An organization can still opt out; that decision is an EMPLOYEE_RECORDS record in the existing external-processing
 * approvals. The organization and role come from the verified database user, never the request.
 */
@RestController
@RequestMapping("/api/myhr/organization-settings/wavy-ai")
@RequiredArgsConstructor
public class WavyAiSettingsController {
    private static final Set<UserRole> ADMIN = Set.of(UserRole.COMPANY_ADMIN);

    private final ExternalProcessingApprovalService approvalService;
    private final MyHrActorResolver actorResolver;

    @GetMapping
    public ApiResponse<WavyAiStatusResponse> status(HttpServletRequest request) {
        return new ApiResponse<>(true, "Wavy AI", approvalService.wavyAiStatus(actorResolver.resolve(request, ADMIN)));
    }

    @PostMapping("/disable")
    public ApiResponse<List<ExternalProcessingApprovalResponse>> disable(
            HttpServletRequest request, @Valid @RequestBody ExternalProcessingApprovalRequests.WavyAiDisablement body) {
        return new ApiResponse<>(true, "Wavy AI disabled", approvalService.disableWavyAi(
                actorResolver.resolve(request, ADMIN), body.reason()));
    }
}
