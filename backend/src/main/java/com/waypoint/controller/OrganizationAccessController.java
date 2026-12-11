package com.waypoint.controller;

import com.waypoint.common.ApiResponse;
import com.waypoint.exception.BusinessException;
import com.waypoint.security.CurrentUserResolver;
import com.waypoint.service.OrganizationAccessService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/myhr/access")
@RequiredArgsConstructor
class OrganizationAccessController {
    private final CurrentUserResolver actors;
    private final OrganizationAccessService access;

    @GetMapping("/me")
    ApiResponse<Set<OrganizationAccessService.Permission>> mine(HttpServletRequest request) {
        return new ApiResponse<>(true, "Delegated permissions", access.capabilities(actors.resolveUserId(request)));
    }

    @GetMapping("/directory")
    ApiResponse<List<OrganizationAccessService.DirectoryEntry>> directory(
            HttpServletRequest request, @RequestParam(defaultValue = "0") int page) {
        if (page < 0 || page > 1000) throw new BusinessException("Choose a page from 0 to 1000.");
        return new ApiResponse<>(true, "Delegated employee directory", access.directory(actors.resolveUserId(request), page));
    }

    @GetMapping("/employees")
    ApiResponse<List<OrganizationAccessService.EmployeeOption>> employees(
            HttpServletRequest request, @RequestParam(defaultValue = "") String search,
            @RequestParam(defaultValue = "") String excludeUserId) {
        if (search.length() > 100) throw new BusinessException("Search is too long.");
        return new ApiResponse<>(true, "Eligible employees",
                access.candidates(actors.resolveUserId(request), search, excludeUserId));
    }

    @GetMapping("/accounts/{userId}")
    ApiResponse<OrganizationAccessService.AccessView> get(HttpServletRequest request, @PathVariable String userId) {
        return new ApiResponse<>(true, "Organization access", access.get(actors.resolveUserId(request), userId));
    }

    @PutMapping("/accounts/{userId}")
    ApiResponse<OrganizationAccessService.AccessView> update(HttpServletRequest request, @PathVariable String userId,
            @Valid @RequestBody OrganizationAccessService.Update body) {
        return new ApiResponse<>(true, "Organization access updated",
                access.update(actors.resolveUserId(request), userId, body));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ApiResponse<Void>> conflict(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(new ApiResponse<>(false, failure.getReason(), null));
    }
}
