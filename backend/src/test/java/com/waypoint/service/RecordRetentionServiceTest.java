package com.waypoint.service;

import com.waypoint.entity.DocumentRequest;
import com.waypoint.entity.StoredDocument;
import com.waypoint.entity.Timesheet;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.DocumentType;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.BusinessException;
import com.waypoint.security.MyHrAuthenticatedUserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RecordRetentionServiceTest {
    @Mock MongoTemplate mongo;
    @Mock ObjectProvider<DocumentService> provider;
    @Mock DocumentService storage;
    @Mock MyHrAuthenticatedUserService users;
    @Mock AuditService audit;

    private RecordRetentionService service() {
        return new RecordRetentionService(mongo, provider, users, audit,
                Clock.fixed(Instant.parse("2026-12-14T12:00:00Z"), ZoneOffset.UTC));
    }

    private void authorize() {
        when(users.require("admin", Set.of(UserRole.COMPANY_ADMIN), false)).thenReturn(
                new MyHrAuthenticatedUserService.AuthenticatedMyHrUser("admin", "ADMIN", "a@example.com",
                        UserRole.COMPANY_ADMIN, "org", AccountStatus.ACTIVE, false));
    }

    @Test
    void handlesShortMonthsAndLeapYears() {
        assertThat(RecordRetentionService.through(LocalDate.of(2026, 2, 28), 6)).isEqualTo("2025-08-31");
        assertThat(RecordRetentionService.through(LocalDate.of(2025, 2, 28), 12)).isEqualTo("2024-02-29");
    }

    @Test
    void previewIsReadOnlyAndProtectsSharedAttachments() {
        authorize();
        when(mongo.find(any(Query.class), eq(Timesheet.class))).thenReturn(List.of(Timesheet.builder().id("s").build()));
        when(mongo.find(any(Query.class), eq(StoredDocument.class))).thenReturn(List.of(
                StoredDocument.builder().id("shared").documentType(DocumentType.TIMESHEET_SUPPORTING_DOCUMENT).build(),
                StoredDocument.builder().id("file").documentType(DocumentType.REQUESTED_DOCUMENT).build()));
        when(mongo.find(any(Query.class), eq(DocumentRequest.class))).thenReturn(List.of());
        when(mongo.stream(any(Query.class), eq(Timesheet.class))).thenReturn(Stream.of(
                Timesheet.builder().supportingDocumentIds(List.of("shared")).build()));
        when(mongo.getCollectionName(DocumentRequest.class)).thenReturn("document_requests");
        when(mongo.stream(any(Query.class), eq(org.bson.Document.class), eq("document_requests"))).thenReturn(Stream.empty());
        var result = service().preview("admin");
        assertThat(result.enabled()).isFalse();
        assertThat(result.timesheetsThrough()).isEqualTo("2026-06-14");
        assertThat(result.documentsThrough()).isEqualTo("2025-12-14");
        assertThat(result.timesheets()).isOne();
        assertThat(result.attachments()).isZero();
        assertThat(result.files()).isOne();
        verify(mongo, never()).remove(any(Query.class), any(Class.class));
        verifyNoInteractions(provider, storage);
    }

    @Test
    void changedBatchWithSameCountCannotBeApproved() {
        authorize();
        when(mongo.find(any(Query.class), eq(Timesheet.class))).thenReturn(
                List.of(Timesheet.builder().id("old").build()), List.of(Timesheet.builder().id("new").build()));
        when(mongo.find(any(Query.class), eq(DocumentRequest.class))).thenReturn(List.of());
        when(mongo.find(any(Query.class), eq(StoredDocument.class))).thenReturn(List.of());
        String token = service().preview("admin").token();
        assertThatThrownBy(() -> service().enable("admin", token)).isInstanceOf(BusinessException.class);
        verify(mongo, never()).insert(any(RecordRetentionService.Policy.class));
        verifyNoInteractions(storage);
    }

    @Test
    void approvedBatchDeletesRecordsAndRechecksFilesBeforeRemoval() {
        authorize();
        when(provider.getIfAvailable()).thenReturn(storage);
        when(mongo.find(any(Query.class), eq(StoredDocument.class))).thenReturn(List.of(
                StoredDocument.builder().id("attachment").documentType(DocumentType.TIMESHEET_SUPPORTING_DOCUMENT).build(),
                StoredDocument.builder().id("file").documentType(DocumentType.REQUESTED_DOCUMENT).build()));
        when(mongo.find(any(Query.class), eq(Timesheet.class))).thenReturn(List.of(Timesheet.builder().id("s").build()));
        when(mongo.find(any(Query.class), eq(DocumentRequest.class))).thenReturn(List.of(DocumentRequest.builder().id("r").build()));
        when(mongo.exists(any(Query.class), eq(RecordRetentionService.Policy.class))).thenReturn(false, false, true);
        when(mongo.exists(any(Query.class), eq(Timesheet.class))).thenReturn(true);
        when(mongo.exists(any(Query.class), eq(DocumentRequest.class))).thenReturn(false);
        var service = service();
        var preview = service.preview("admin");
        assertThat(preview.attachments()).isOne();
        service.enable("admin", preview.token());
        verify(mongo).remove(any(Query.class), eq(Timesheet.class));
        verify(mongo).remove(any(Query.class), eq(DocumentRequest.class));
        verify(storage).delete("file");
        verify(storage, never()).delete("attachment");
    }

    @Test
    void preservesHistoricalVersionsAndListsOfAttachments() {
        var ids = new java.util.HashSet<String>();
        var request = new org.bson.Document("documentVersions", List.of(new org.bson.Document("documentId", "version")))
                .append("attachmentDocumentIds", List.of("a", "b"));
        RecordRetentionService.collectIds(request, "documentVersions.documentId", ids);
        RecordRetentionService.collectIds(request, "attachmentDocumentIds", ids);
        assertThat(ids).containsExactlyInAnyOrder("version", "a", "b");
    }

    @Test
    void noScheduledCleanupWithoutApproval() {
        service().runDaily();
        verify(mongo).findAll(RecordRetentionService.Policy.class);
        verifyNoMoreInteractions(mongo);
        verifyNoInteractions(storage);
    }
}
