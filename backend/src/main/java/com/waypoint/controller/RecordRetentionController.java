package com.waypoint.controller;

import com.waypoint.common.ApiResponse;
import com.waypoint.security.CurrentUserResolver;
import com.waypoint.service.RecordRetentionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/myhr/organization-settings/retention")
@RequiredArgsConstructor
public class RecordRetentionController {
    private final RecordRetentionService retention;
    private final CurrentUserResolver users;

    public record Confirmation(@NotBlank String token) {}

    @GetMapping("/preview")
    public ApiResponse<RecordRetentionService.Preview> preview(HttpServletRequest request) {
        return new ApiResponse<>(true, "Retention preview", retention.preview(users.resolveUserId(request)));
    }

    @PostMapping("/enable")
    public ApiResponse<Void> enable(HttpServletRequest request, @Valid @RequestBody Confirmation confirmation) {
        retention.enable(users.resolveUserId(request), confirmation.token());
        return new ApiResponse<>(true, "Daily cleanup enabled", null);
    }

    @PostMapping("/pause")
    public ApiResponse<Void> pause(HttpServletRequest request) {
        retention.pause(users.resolveUserId(request));
        return new ApiResponse<>(true, "Daily cleanup paused", null);
    }
}
