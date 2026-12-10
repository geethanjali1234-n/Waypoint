package com.waypoint.service;

import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.RequestedDocumentType;

/**
 * The workflow step an open document request is in, and who has to take it. One definition, read from the existing
 * business rules rather than invented: the reminder workflows in {@link DocumentRequestReminderRules} (who prepares,
 * revises, sends, reviews or corrects) and the approval rule in {@link OfferLetterApprovalService#requiresApproval}
 * (which documents a Company Admin approves). Read-only: it grants or changes no permission. Wavy's review-queue counts
 * and its item lists both use it, so a count and the list behind it can never disagree.
 *
 * <pre>
 * Step              Requests                                                     Who acts
 * PROVIDE_DOCUMENT  not approval-workflow, PENDING (HR asked for a document)     the person it is requested from
 * PREPARE           PENDING, to manager / offer letter / I-983                   the assigned recipient
 * REVISE            approval workflow, RETURNED_FOR_CORRECTION (Admin returned)  the assigned recipient
 * SEND              approval workflow, APPROVED (approved, not yet sent)         the assigned recipient
 * ADMIN_APPROVAL    approval workflow, SUBMITTED                                 any Company Admin
 * I983_REVIEW       I-983 to manager, SUBMITTED                                  the assigned HR reviewer
 * I983_CORRECTION   I-983 to manager, RETURNED_FOR_CORRECTION                    the employee who submitted it
 * NO_STEP           open, but no workflow defines a next step (e.g. an employee  nobody named
 *                   upload left in SUBMITTED)
 * CLOSED            FULFILLED, REJECTED, CANCELLED, an approved I-983            -
 * </pre>
 */
public final class DocumentRequestWorkflow {

    private DocumentRequestWorkflow() {
    }

    public enum Step { PROVIDE_DOCUMENT, PREPARE, REVISE, SEND, ADMIN_APPROVAL, I983_REVIEW, I983_CORRECTION, NO_STEP, CLOSED }

    /** Who takes a step: the person the request is assigned to, the person who made it, or any Company Admin. */
    public enum Party { RECIPIENT, REQUESTER, ANY_COMPANY_ADMIN, NOBODY }

    public static Step step(String direction, RequestedDocumentType type, DocumentRequestStatus status) {
        if (status == null) return Step.NO_STEP;
        switch (status) {
            case FULFILLED, REJECTED, CANCELLED -> { return Step.CLOSED; }
            default -> { }
        }
        boolean toManager = DocumentRequestReminderRules.TO_MANAGER.equals(direction);
        if (type == RequestedDocumentType.I983 && toManager) {
            return switch (status) {
                case PENDING -> Step.PREPARE;
                case SUBMITTED -> Step.I983_REVIEW;
                case RETURNED_FOR_CORRECTION -> Step.I983_CORRECTION;
                default -> Step.CLOSED;
            };
        }
        if (OfferLetterApprovalService.requiresApproval(type, direction)) {
            return switch (status) {
                case PENDING -> Step.PREPARE;
                case SUBMITTED -> Step.ADMIN_APPROVAL;
                case RETURNED_FOR_CORRECTION -> Step.REVISE;
                case APPROVED -> Step.SEND;
                default -> Step.NO_STEP;
            };
        }
        return status == DocumentRequestStatus.PENDING ? Step.PROVIDE_DOCUMENT : Step.NO_STEP;
    }

    public static Party party(Step step) {
        return switch (step) {
            case PROVIDE_DOCUMENT, PREPARE, REVISE, SEND, I983_REVIEW -> Party.RECIPIENT;
            case I983_CORRECTION -> Party.REQUESTER;
            case ADMIN_APPROVAL -> Party.ANY_COMPANY_ADMIN;
            case NO_STEP, CLOSED -> Party.NOBODY;
        };
    }

    /** The user id of the one person who takes the step, or null when it is any Company Admin or nobody. */
    public static String actingUserId(Step step, String requestedByUserId, String requestedForUserId) {
        return switch (party(step)) {
            case RECIPIENT -> requestedForUserId;
            case REQUESTER -> requestedByUserId;
            default -> null;
        };
    }

    /** A decision on submitted work (approve, or review a Signed I-983), as opposed to preparing or providing something. */
    public static boolean isApproval(Step step) {
        return step == Step.ADMIN_APPROVAL || step == Step.I983_REVIEW;
    }

    public static boolean isOpen(Step step) {
        return step != Step.CLOSED;
    }

    /** What the step is, in a few words ("awaiting Company Admin approval"). */
    public static String describe(Step step) {
        return switch (step) {
            case PROVIDE_DOCUMENT -> "awaiting the requested document";
            case PREPARE -> "awaiting preparation";
            case REVISE -> "returned by the Company Admin, awaiting revision";
            case SEND -> "approved, awaiting sending";
            case ADMIN_APPROVAL -> "awaiting Company Admin approval";
            case I983_REVIEW -> "awaiting I-983 review";
            case I983_CORRECTION -> "returned, awaiting the employee's correction";
            case NO_STEP -> "open, with no further workflow step defined";
            case CLOSED -> "closed";
        };
    }
}
