package com.waypoint.controller;

import com.waypoint.dto.myhr.WavyAiStatusResponse;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.ForbiddenException;
import com.waypoint.exception.GlobalExceptionHandler;
import com.waypoint.security.MyHrActorResolver;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import com.waypoint.service.ExternalProcessingApprovalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Organization Settings route for Wavy AI status and the organization's opt-out: Company Admin only, identity from the
 * token. There is no activation endpoint.
 */
class WavyAiSettingsControllerTest {

    private static final Set<UserRole> ADMIN = Set.of(UserRole.COMPANY_ADMIN);
    private final MyHrActorResolver resolver = mock(MyHrActorResolver.class);
    private final ExternalProcessingApprovalService service = mock(ExternalProcessingApprovalService.class);
    private final VerifiedMyHrActor admin = TestActors.companyAdmin("admin-1", "org-1");
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new WavyAiSettingsController(service, resolver))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void statusIsReadForTheVerifiedAdmin() throws Exception {
        when(resolver.resolve(any(), eq(ADMIN))).thenReturn(admin);
        when(service.wavyAiStatus(admin)).thenReturn(new WavyAiStatusResponse(false, List.of()));
        mockMvc.perform(get("/api/myhr/organization-settings/wavy-ai"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.enabled").value(false));
    }

    @Test
    void theOrganizationComesFromTheTokenNotTheBody() throws Exception {
        when(resolver.resolve(any(), eq(ADMIN))).thenReturn(admin);
        mockMvc.perform(post("/api/myhr/organization-settings/wavy-ai/disable").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"Pause\",\"organizationId\":\"org-attacker\"}")).andExpect(status().isOk());
        verify(service).disableWavyAi(admin, "Pause");
    }

    @Test
    void hrAndEmployeesAreRefusedBeforeTheService() throws Exception {
        when(resolver.resolve(any(), eq(ADMIN))).thenThrow(new ForbiddenException("Company Admin only"));
        mockMvc.perform(get("/api/myhr/organization-settings/wavy-ai")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/myhr/organization-settings/wavy-ai/disable").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"Pause\"}")).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void thereIsNoActivationEndpoint() throws Exception {
        when(resolver.resolve(any(), eq(ADMIN))).thenReturn(admin);
        mockMvc.perform(post("/api/myhr/organization-settings/wavy-ai/enable").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalReference\":\"Board-1\",\"acknowledgeExternalTransmission\":true}"))
                .andExpect(status().isNotFound());
        verifyNoInteractions(service);
    }
}
