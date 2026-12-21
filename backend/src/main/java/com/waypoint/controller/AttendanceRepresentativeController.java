package com.waypoint.controller;

import com.waypoint.common.ApiResponse;
import com.waypoint.dto.myhr.AttendanceRepresentativeAssignmentRequest;
import com.waypoint.dto.myhr.AttendanceRepresentativeAssignmentResponse;
import com.waypoint.security.CurrentUserResolver;
import com.waypoint.service.AttendanceRepresentativeAssignmentService;
import com.waypoint.entity.AttendanceRepresentativeAssignment;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/myhr/attendance/representatives")
@RequiredArgsConstructor
public class AttendanceRepresentativeController {

    private final CurrentUserResolver currentUserResolver;
    private final AttendanceRepresentativeAssignmentService service;

    @GetMapping
    public ApiResponse<List<AttendanceRepresentativeAssignmentResponse>> list(
            HttpServletRequest request,
            @RequestParam(defaultValue = "false") boolean activeOnly) {
        return new ApiResponse<>(true, "Representative assignments", service.list(user(request), activeOnly));
    }

    @GetMapping("/me")
    public ApiResponse<List<AttendanceRepresentativeAssignmentResponse>> mine(HttpServletRequest request) {
        return new ApiResponse<>(true, "Your representative assignments", service.mine(user(request)));
    }

    @GetMapping("/console-context")
    public ApiResponse<AttendanceRepresentativeAssignmentResponse> consoleContext(HttpServletRequest request) {
        String userId = user(request);
        AttendanceRepresentativeAssignment assignment = service.requireActiveAssignment(userId, organizationId(userId));
        return new ApiResponse<>(true, "Representative console authorized", service.toResponseForAuthorizedUser(assignment));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<AttendanceRepresentativeAssignmentResponse>> create(
            HttpServletRequest request,
            @Valid @RequestBody AttendanceRepresentativeAssignmentRequest body) {
        AttendanceRepresentativeAssignmentResponse result = service.create(user(request), body);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new ApiResponse<>(true, "Representative assigned", result));
    }

    @DeleteMapping("/{assignmentId}")
    public ApiResponse<AttendanceRepresentativeAssignmentResponse> deactivate(
            HttpServletRequest request, @PathVariable String assignmentId) {
        return new ApiResponse<>(true, "Representative assignment deactivated",
                service.deactivate(user(request), assignmentId));
    }

    private String user(HttpServletRequest request) {
        return currentUserResolver.resolveUserId(request);
    }

    private String organizationId(String userId) {
        return service.organizationIdFor(userId);
    }
}
