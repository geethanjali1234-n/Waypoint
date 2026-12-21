package com.waypoint.controller;

import com.waypoint.common.ApiResponse;
import com.waypoint.dto.myhr.AttendanceCampusRequest;
import com.waypoint.dto.myhr.AttendanceCampusResponse;
import com.waypoint.security.CurrentUserResolver;
import com.waypoint.service.AttendanceCampusService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/myhr/attendance/campuses")
@RequiredArgsConstructor
public class AttendanceCampusController {
    private final CurrentUserResolver currentUserResolver;
    private final AttendanceCampusService service;

    @GetMapping
    public ApiResponse<List<AttendanceCampusResponse>> list(HttpServletRequest request,
                                                            @RequestParam(defaultValue = "false") boolean activeOnly) {
        return new ApiResponse<>(true, "Attendance campuses", service.list(user(request), activeOnly));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<AttendanceCampusResponse>> create(HttpServletRequest request,
                                                                         @Valid @RequestBody AttendanceCampusRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(new ApiResponse<>(true, "Campus created",
                service.create(user(request), body)));
    }

    @DeleteMapping("/{campusId}")
    public ApiResponse<AttendanceCampusResponse> deactivate(HttpServletRequest request, @PathVariable String campusId) {
        return new ApiResponse<>(true, "Campus deactivated", service.deactivate(user(request), campusId));
    }

    private String user(HttpServletRequest request) { return currentUserResolver.resolveUserId(request); }
}
