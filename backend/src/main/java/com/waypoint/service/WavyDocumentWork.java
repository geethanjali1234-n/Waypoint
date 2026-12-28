package com.waypoint.service;

import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.RequestedDocumentType;

/** How Wavy words and counts document work, from the steps {@link DocumentRequestWorkflow} defines. Wavy only. */
final class WavyDocumentWork {

    private WavyDocumentWork() {
    }

    /**
     * The kind of work a step asks for, as the Document Approvals page (decisions on submitted work) and the Document
     * Requests page (preparing, revising and sending) separate it. One definition for every list, count and total.
     */
    public enum Work {
        APPROVAL("approval decision on submitted work"),
        PREPARATION("preparation (provide or prepare the document)"),
        REVISION("revision of returned work"),
        SENDING("sending the approved document");

        private final String label;

        Work(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** The kind of work the step is; null when it asks for none (no step defined, or closed). */
    public static Work work(DocumentRequestWorkflow.Step step) {
        return switch (step) {
            case ADMIN_APPROVAL, I983_REVIEW -> Work.APPROVAL;
            case PROVIDE_DOCUMENT, PREPARE -> Work.PREPARATION;
            case REVISE, I983_CORRECTION -> Work.REVISION;
            case SEND -> Work.SENDING;
            case NO_STEP, CLOSED -> null;
        };
    }

    /**
     * The Document Requests page's "Needs action" rule, which the dashboard's "Document requests" figure also uses
     * (DocumentRequestService#dashboardSummary): for a Company Admin every request awaiting preparation and every Signed
     * I-983 awaiting review, whoever it is assigned to; for HR those assigned to them, and also their documents the Admin
     * returned or approved. It is wider than {@link DocumentRequestWorkflow#party} for a Company Admin, who may handle any of them.
     */
    public static boolean needsActionOnPage(boolean companyAdmin, boolean assignedToUser, String direction,
                                            RequestedDocumentType type, DocumentRequestStatus status) {
        boolean preparation = status == DocumentRequestStatus.PENDING
                && DocumentRequestReminderRules.TO_MANAGER.equals(direction);
        boolean i983Review = type == RequestedDocumentType.I983 && status == DocumentRequestStatus.SUBMITTED;
        if (companyAdmin) return preparation || i983Review;
        boolean approvalFollowUp = type != RequestedDocumentType.I983
                && (status == DocumentRequestStatus.RETURNED_FOR_CORRECTION || status == DocumentRequestStatus.APPROVED);
        return assignedToUser && (preparation || i983Review || approvalFollowUp);
    }
}
