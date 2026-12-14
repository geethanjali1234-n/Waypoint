package com.waypoint.service;

import com.waypoint.entity.DocumentRequest;
import com.waypoint.entity.StoredDocument;
import com.waypoint.entity.Timesheet;
import com.waypoint.enums.AuditActionType;
import com.waypoint.enums.DocumentType;
import com.waypoint.enums.StorageProvider;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.BusinessException;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

@Service
@RequiredArgsConstructor
@Slf4j
public class RecordRetentionService {
    private static final Set<DocumentType> ATTACHMENTS = Set.of(
            DocumentType.TIMESHEET_SUPPORTING_DOCUMENT, DocumentType.TIMESHEET);
    private static final Set<DocumentType> DOCUMENTS = Set.of(
            DocumentType.REQUESTED_DOCUMENT, DocumentType.EMPLOYEE_PROFILE_DOCUMENT);
    private static final List<String> REQUEST_FILES = List.of(
            "attachmentDocumentIds", "fulfilledDocumentId", "employeeSignatureDocumentId",
            "signedResponseDocumentId", "originalDocumentId", "currentDocumentId", "organizationSignedDocumentId",
            "documentVersions.documentId", "documentVersions.basedOnDocumentId", "history.documentId",
            "offerLetterApproval.submittedDocumentId", "offerLetterApproval.approvedDocumentId");

    private final MongoTemplate mongo;
    private final ObjectProvider<DocumentService> documents;
    private final MyHrAuthenticatedUserService users;
    private final AuditService audit;
    private final Clock clock;

    @Document("myhr_retention_policies")
    record Policy(@Id String organizationId, String enabledBy, LocalDateTime enabledAt) {}

    public record Preview(boolean enabled, LocalDate timesheetsThrough, LocalDate documentsThrough,
                          int timesheets, int attachments, int requests, int files, String token) {}

    record Candidate(String id, LocalDateTime created, LocalDateTime updated) {}
    record Plan(Preview preview, List<Candidate> timesheets, List<Candidate> requests, List<StoredDocument> files) {}

    private AuthenticatedMyHrUser admin(String userId) {
        return users.require(userId, Set.of(UserRole.COMPANY_ADMIN), false);
    }

    public Preview preview(String userId) {
        var actor = admin(userId);
        return plan(actor.organizationId()).preview();
    }

    public void enable(String userId, String token) {
        var actor = admin(userId);
        String org = actor.organizationId();
        Plan plan = plan(org);
        if (plan.preview.enabled || !plan.preview.token.equals(token)) {
            throw new BusinessException("The retention preview changed. Review a fresh preview before continuing.");
        }
        if (documents.getIfAvailable() == null) throw new BusinessException("Document storage is unavailable.");
        mongo.insert(new Policy(org, actor.userId(), LocalDateTime.now(clock)));
        audit.record(actor, AuditActionType.ORGANIZATION_SETTINGS_UPDATED, "ORGANIZATION", org,
                "Record retention", "Enabled daily cleanup after reviewing expired records", null, plan.preview);
        cleanup(org, plan);
    }

    public void pause(String userId) {
        var actor = admin(userId);
        String org = actor.organizationId();
        mongo.remove(query(where("_id").is(org)), Policy.class);
        audit.record(actor, AuditActionType.ORGANIZATION_SETTINGS_UPDATED, "ORGANIZATION", org,
                "Record retention", "Paused daily cleanup", null, null);
    }

    @Scheduled(cron = "0 15 3 * * *", zone = "America/Chicago")
    public void runDaily() {
        for (Policy policy : mongo.findAll(Policy.class)) {
            try {
                cleanup(policy.organizationId, plan(policy.organizationId));
            } catch (RuntimeException failure) {
                log.error("Retention cleanup failed for organization {}", policy.organizationId, failure);
            }
        }
    }

    private Plan plan(String org) {
        LocalDate today = LocalDate.now(clock);
        LocalDate sheetsThrough = through(today, 6);
        LocalDate docsThrough = through(today, 12);
        var sheets = expired(org, sheetsThrough);
        sheets.fields().include("createdAt", "updatedAt");
        var timesheets = mongo.find(sheets, Timesheet.class).stream()
                .map(s -> new Candidate(s.getId(), s.getCreatedAt(), s.getUpdatedAt())).toList();
        var requestsQuery = expired(org, docsThrough);
        requestsQuery.fields().include("createdAt", "updatedAt");
        var requests = mongo.find(requestsQuery, DocumentRequest.class).stream()
                .map(r -> new Candidate(r.getId(), r.getCreatedAt(), r.getUpdatedAt())).toList();

        Query filesQuery = query(where("organizationId").is(org).and("storageProvider").is(StorageProvider.R2)
                .orOperator(fileAge(ATTACHMENTS, sheetsThrough), fileAge(DOCUMENTS, docsThrough)));
        filesQuery.fields().include("documentType", "createdAt", "relatedEntityId", "relatedEntityType");
        var candidates = mongo.find(filesQuery, StoredDocument.class);
        var files = candidates.isEmpty() ? candidates : unreferenced(org, candidates, sheetsThrough, docsThrough);
        int attachments = (int) files.stream().filter(file -> ATTACHMENTS.contains(file.getDocumentType())).count();
        boolean enabled = mongo.exists(query(where("_id").is(org)), Policy.class);
        String token = fingerprint(org, today, timesheets, requests, files);
        return new Plan(new Preview(enabled, sheetsThrough, docsThrough, timesheets.size(), attachments,
                requests.size(), files.size() - attachments, token), timesheets, requests, files);
    }

    // A record dated August 31 reaches six calendar months on the last day of February.
    static LocalDate through(LocalDate today, int months) {
        var cutoff = today.minusMonths(months);
        return today.getDayOfMonth() == today.lengthOfMonth() ? cutoff.withDayOfMonth(cutoff.lengthOfMonth()) : cutoff;
    }

    private static Criteria fileAge(Set<DocumentType> types, LocalDate through) {
        return where("documentType").in(types).and("createdAt").ne(null).lt(through.plusDays(1).atStartOfDay());
    }

    // Only expire complete calendar days. Do not guess the age of undated legacy records.
    static Criteria oldEnough(LocalDate through) {
        var before = through.plusDays(1).atStartOfDay();
        return where("createdAt").ne(null).lt(before).orOperator(
                where("updatedAt").is(null), where("updatedAt").lt(before));
    }

    private static Query expired(String org, LocalDate through) {
        return query(where("organizationId").is(org).andOperator(oldEnough(through)));
    }

    // Project just the reference fields, once per collection, rather than querying for every old file.
    private List<StoredDocument> unreferenced(String org, List<StoredDocument> candidates,
                                              LocalDate sheetsThrough, LocalDate docsThrough) {
        Set<String> keep = new HashSet<>();
        Set<String> retainedRequests = new HashSet<>();
        var sheets = query(where("organizationId").is(org).norOperator(oldEnough(sheetsThrough)));
        sheets.fields().include("supportingDocumentIds");
        try (var rows = mongo.stream(sheets, Timesheet.class)) {
            rows.map(Timesheet::getSupportingDocumentIds).filter(java.util.Objects::nonNull).forEach(keep::addAll);
        }
        var requests = query(where("organizationId").is(org).norOperator(oldEnough(docsThrough)));
        requests.fields().include(REQUEST_FILES.toArray(String[]::new));
        try (var rows = mongo.stream(requests, org.bson.Document.class, mongo.getCollectionName(DocumentRequest.class))) {
            rows.forEach(row -> {
                retainedRequests.add(String.valueOf(row.get("_id")));
                for (String path : REQUEST_FILES) collectIds(row, path, keep);
            });
        }
        return candidates.stream().filter(file -> !keep.contains(file.getId()))
                .filter(file -> !"DOCUMENT_REQUEST".equals(file.getRelatedEntityType())
                        || !retainedRequests.contains(file.getRelatedEntityId())).toList();
    }

    static void collectIds(Object value, String path, Set<String> target) {
        if (value instanceof List<?> list) {
            list.forEach(item -> collectIds(item, path, target));
        } else if (value instanceof Map<?, ?> map) {
            int dot = path.indexOf('.');
            collectIds(map.get(dot < 0 ? path : path.substring(0, dot)), dot < 0 ? "" : path.substring(dot + 1), target);
        } else if (value instanceof String id && path.isEmpty()) {
            target.add(id);
        }
    }

    private boolean referenced(String org, StoredDocument file) {
        String id = file.getId();
        if (ATTACHMENTS.contains(file.getDocumentType()) && mongo.exists(query(where("organizationId").is(org)
                .and("supportingDocumentIds").is(id)), Timesheet.class)) return true;
        var links = new ArrayList<Criteria>();
        for (String field : REQUEST_FILES) links.add(where(field).is(id));
        if ("DOCUMENT_REQUEST".equals(file.getRelatedEntityType()) && file.getRelatedEntityId() != null) {
            links.add(where("_id").is(file.getRelatedEntityId()));
        }
        return mongo.exists(query(where("organizationId").is(org).orOperator(links)), DocumentRequest.class);
    }

    private void cleanup(String org, Plan plan) {
        DocumentService storage = documents.getIfAvailable();
        if (storage == null || !mongo.exists(query(where("_id").is(org)), Policy.class)) return;
        for (var item : plan.timesheets) removeUnchanged(org, item, Timesheet.class);
        for (var item : plan.requests) removeUnchanged(org, item, DocumentRequest.class);
        for (var file : plan.files) {
            try {
                if (!referenced(org, file)) storage.delete(file.getId());
            } catch (RuntimeException failure) {
                // DocumentService deletes the object first. Metadata remains eligible for the next daily retry.
                log.error("Could not remove expired file {} in organization {}", file.getId(), org, failure);
            }
        }
    }

    private void removeUnchanged(String org, Candidate record, Class<?> type) {
        mongo.remove(query(where("_id").is(record.id).and("organizationId").is(org)
                .and("createdAt").is(record.created).and("updatedAt").is(record.updated)), type);
    }

    // Bind confirmation to the exact batch, even if different records now produce the same counts.
    static String fingerprint(String org, LocalDate date, List<Candidate> sheets,
                              List<Candidate> requests, List<StoredDocument> files) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            hash.update((org + ":" + date).getBytes(StandardCharsets.UTF_8));
            for (var group : List.of(sheets, requests)) {
                hash.update((byte) 0);
                group.stream().sorted(Comparator.comparing(Candidate::id))
                        .forEach(row -> hash.update(row.toString().getBytes(StandardCharsets.UTF_8)));
            }
            hash.update((byte) 0);
            files.stream().map(StoredDocument::getId).sorted()
                    .forEach(id -> hash.update(id.getBytes(StandardCharsets.UTF_8)));
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
