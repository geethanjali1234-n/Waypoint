package com.waypoint.controller;

import com.waypoint.common.ApiResponse;
import com.waypoint.dto.myhr.*;
import com.waypoint.enums.AttendanceSessionStatus;
import com.waypoint.security.CurrentUserResolver;
import com.waypoint.service.AttendanceSessionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.util.List;

@RestController @RequestMapping("/api/myhr/attendance") @RequiredArgsConstructor
public class AttendanceSessionController {
    private final CurrentUserResolver currentUserResolver;
    private final AttendanceSessionService service;

    @GetMapping("/employees/search")
    public ApiResponse<List<AttendanceEmployeeLookupResponse>> lookup(HttpServletRequest request, @RequestParam(required = false) String q) {
        return new ApiResponse<>(true, "Attendance employees", service.lookup(user(request), q));
    }
    @PostMapping("/events/tap-in")
    public ResponseEntity<ApiResponse<AttendanceSessionResponse>> tapIn(HttpServletRequest request, @Valid @RequestBody AttendanceTapInRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(new ApiResponse<>(true, "Attendance tap-in recorded", service.tapIn(user(request), body)));
    }
    @PostMapping("/events/{eventId}/tap-out")
    public ApiResponse<AttendanceSessionResponse> tapOut(HttpServletRequest request, @PathVariable String eventId) {
        return new ApiResponse<>(true, "Attendance tap-out recorded", service.tapOut(user(request), eventId, false, null));
    }
    @PostMapping("/events/{eventId}/manual-tap-out")
    public ApiResponse<AttendanceSessionResponse> manualTapOut(HttpServletRequest request, @PathVariable String eventId, @Valid @RequestBody AttendanceManualTapOutRequest body) {
        return new ApiResponse<>(true, "Attendance tap-out corrected", service.tapOut(user(request), eventId, true, body));
    }
    @GetMapping("/events")
    public ApiResponse<AttendanceSessionPageResponse> events(HttpServletRequest request,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) String vendor, @RequestParam(required = false) String campus,
            @RequestParam(required = false) String employee, @RequestParam(required = false) AttendanceSessionStatus status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        return new ApiResponse<>(true, "Attendance events", service.list(user(request), startDate, endDate, vendor, campus, employee, status, page, size));
    }
    @GetMapping("/events/open")
    public ApiResponse<List<AttendanceSessionResponse>> openEvents(HttpServletRequest request) {
        return new ApiResponse<>(true, "Open attendance events", service.openSessions(user(request)));
    }
    @GetMapping("/insights/events")
    public ApiResponse<AttendanceSessionPageResponse> insights(HttpServletRequest request, @RequestParam LocalDate startDate, @RequestParam LocalDate endDate, @RequestParam String vendor, @RequestParam String campus) {
        return new ApiResponse<>(true, "Attendance insights", service.insights(user(request), startDate, endDate, vendor, campus));
    }
    @GetMapping("/summary")
    public ApiResponse<AttendanceSummaryResponse> summary(HttpServletRequest request,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
        return new ApiResponse<>(true, "Attendance summary", service.summary(user(request), startDate, endDate));
    }
    private String user(HttpServletRequest request) { return currentUserResolver.resolveUserId(request); }
}
