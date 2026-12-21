package com.waypoint.controller;

import com.waypoint.dto.myhr.AttendanceRepresentativeAssignmentResponse;
import com.waypoint.entity.AttendanceRepresentativeAssignment;
import com.waypoint.security.CurrentUserResolver;
import com.waypoint.security.JwtService;
import com.waypoint.service.AttendanceRepresentativeAssignmentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AttendanceRepresentativeController.class)
class AttendanceRepresentativeControllerTest {
    @Autowired MockMvc mockMvc;
    @MockitoBean CurrentUserResolver currentUserResolver;
    @MockitoBean JwtService jwtService;
    @MockitoBean AttendanceRepresentativeAssignmentService service;

    @Test
    void meUsesAuthenticatedUserOnly() throws Exception {
        when(currentUserResolver.resolveUserId(any())).thenReturn("rep-1");
        when(service.mine("rep-1")).thenReturn(List.of(response()));

        mockMvc.perform(get("/api/myhr/attendance/representatives/me")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].representativeUserId").value("rep-1"));
        verify(service).mine("rep-1");
    }

    @Test
    void consoleContextRequiresServiceAuthorization() throws Exception {
        when(currentUserResolver.resolveUserId(any())).thenReturn("rep-1");
        when(service.organizationIdFor("rep-1")).thenReturn("org-1");
        when(service.requireActiveAssignment("rep-1", "org-1")).thenReturn(AttendanceRepresentativeAssignment.builder().id("a-1").build());
        when(service.toResponseForAuthorizedUser(any())).thenReturn(response());

        mockMvc.perform(get("/api/myhr/attendance/representatives/console-context")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value("a-1"));
        verify(service).requireActiveAssignment("rep-1", "org-1");
    }

    private AttendanceRepresentativeAssignmentResponse response() {
        return new AttendanceRepresentativeAssignmentResponse("a-1", "rep-1", "Rep One", "E1", "TCS", "Austin",
                true, LocalDate.now(), null, "admin-1", null, null);
    }
}
