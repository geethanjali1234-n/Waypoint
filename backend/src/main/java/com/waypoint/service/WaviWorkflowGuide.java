package com.waypoint.service;

import com.waypoint.enums.UserRole;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The one catalog of how-to knowledge for every My HR operation, by role. It describes the application; it never
 * performs anything and holds no workflow logic of its own: the pages, services, role checks and validations it
 * describes stay the only implementation.
 *
 * <p>Each topic carries the one-line summary the model sees when it chooses guidance, the application operations it
 * explains (the write endpoints, checked by {@code WaviWorkflowGuideCoverageTest} so no operation is left without
 * guidance), and the page labels its text relies on (checked against the frontend source by the same test). The text
 * for a role says what that role can do, where, with which steps, under which rules, and who acts next; when a role
 * cannot do something it says so and who can.
 */
final class WaviWorkflowGuide {
    /**
     * The delegated access scopes as OrganizationAccessService#scope applies them on every request (and
     * DocumentRequestService / TimesheetService check them): stated once, for every role that asks.
     */
    static final String ACCESS_SCOPES = "Scopes: Assigned employees means the people whose current primary reporting "
            + "manager is that account, worked out again on every request, so it follows reporting changes "
            + "automatically (someone reassigned away drops out, a new direct report is included). Selected employees "
            + "means only the specific HR or Employee accounts chosen when the grant was saved; reporting changes do "
            + "not change it. Entire organization means every HR and Employee account in the organization. A grant "
            + "never covers the account's own records. Each permission has its own scope, and one permission never "
            + "extends another. Downloading a released document needs both View released employee documents and Use "
            + "document download action to cover that employee; without the download permission documents can only be "
            + "previewed. View submitted timesheets and Approve and reject submitted timesheets are separate: viewing "
            + "never allows approving, review applies to submitted timesheets of the people the review scope covers, "
            + "and no one can approve their own timesheet. Removing a grant or narrowing its scope takes effect "
            + "immediately.";



    private WaviWorkflowGuide() {
    }

    enum Topic {
        // --- Timesheets -----------------------------------------------------------------------------------------------
        TIMESHEET_ENTRY("enter and submit a timesheet, save or resume a draft, delete a saved draft",
                ops("POST /api/myhr/timesheets", "PUT /api/myhr/timesheets/{}", "DELETE /api/myhr/timesheets/{}",
                        "POST /api/myhr/documents"),
                labels("My Timesheets", "Enter Timesheet", "Start entry", "Upload Timesheet Document",
                        "Document date format", "Enter Hours Manually", "Enter manually", "Fill blank weekdays",
                        "Choose dates for one-tap fill", "Save draft", "Submit timesheet", "Saved drafts", "Delete draft",
                        "Keep editing", "Leave without saving", "Save draft and leave")),
        TIMESHEET_UPLOAD("ONLY file upload problems",
                ops("POST /api/myhr/timesheets/parse-document", "POST /api/myhr/documents/{}/parse-timesheet"),
                labels()),
        TIMESHEET_CORRECTION("fix a draft, or correct hours already submitted or approved",
                ops("PUT /api/myhr/timesheets/{}"),
                labels("Request correction", "Confirm correction")),
        TIMESHEET_REJECTED("what to do after a timesheet was rejected",
                ops("PUT /api/myhr/timesheets/{}", "POST /api/myhr/timesheets"),
                labels("Revise & Resubmit")),
        TIMESHEET_REVIEW("approve or reject submitted timesheets",
                ops("PATCH /api/myhr/timesheets/{}/review"),
                labels("Team Timesheets", "View details", "Reject Timesheet", "Reason for Rejection", "Confirm Rejection")),
        TIMESHEET_STATUS("timesheet history and status, download a timesheet as PDF",
                ops(),
                labels("View Hours", "Explore hours", "Submitted Timesheets", "View history", "Download as PDF")),
        PAYROLL_READINESS("check payroll readiness for a payroll month, send timesheet reminders, download it",
                ops("POST /api/myhr/payroll-readiness/{}/reminders", "POST /api/myhr/payroll-readiness/reminders/bulk"),
                labels("Payroll Readiness", "Payroll Month", "Payroll Year", "Send to selected", "Send to matching filters",
                        "Download")),

        // --- Profile Change Requests ----------------------------------------------------------------------------------
        PROFILE_CHANGE("request a change to your own profile (name, personal email, phone, address, designation, "
                + "employment type or start date)",
                ops("POST /api/myhr/profile-change-requests"),
                labels("Profile Change Requests", "Request a Change", "Request a Profile Change", "Field Name",
                        "Reason for Request", "Submit Request", "Request History")),
        PROFILE_CHANGE_REVIEW("approve or reject profile change requests",
                ops("POST /api/myhr/profile-change-requests/{}/approve", "POST /api/myhr/profile-change-requests/{}/reject"),
                labels("Assigned Requests", "Organization Requests", "Apply Change", "Reject Request", "Confirm Change",
                        "Reason for rejection", "Confirm Rejection")),

        // --- Request Documents ----------------------------------------------------------------------------------------
        DOCUMENT_REQUEST("request a document for yourself, or request documents from an employee",
                ops("POST /api/myhr/document-requests", "POST /api/myhr/document-requests/employee"),
                labels("Request a document", "Request for myself", "Request from employee", "Continue")),
        DOCUMENT_REQUEST_STATUS("document request history, statuses and where to find a request",
                ops(),
                labels("Received requests", "Returned for Correction", "Overdue")),
        DOCUMENT_RESPOND("upload a document someone requested from you, sign and return a document sent to you, "
                + "or reject a request you can't complete",
                ops("POST /api/myhr/document-requests/{}/fulfill", "POST /api/myhr/document-requests/{}/signed-response",
                        "POST /api/myhr/document-requests/{}/reject"),
                labels("Completed document", "Review & Sign", "Reject request")),
        DOCUMENT_PREPARE("prepare a requested letter or document (offer letter, employment verification, experience "
                + "and relieving letter, salary verification, LCA, PERM, I-140, other), submit it for Company Admin "
                + "approval and send it to the employee",
                ops("POST /api/myhr/document-requests/{}/approval/submit",
                        "POST /api/myhr/document-requests/{}/offer-letter/approval/submit",
                        "POST /api/myhr/document-requests/{}/approval/deliver",
                        "POST /api/myhr/document-requests/{}/offer-letter/approval/deliver",
                        "POST /api/myhr/document-requests/{}/offer-letter/email",
                        "POST /api/myhr/document-requests/{}/fulfill"),
                labels("Prepare Offer Letter", "Submit for Admin Approval", "Submit for Signature",
                        "Resubmit for Approval", "Send to Employee", "Send Offer Letter")),
        DOCUMENT_APPROVAL("approve or reject documents HR prepared, before they are sent",
                ops("POST /api/myhr/offer-letter-approvals/{}/approve", "POST /api/myhr/offer-letter-approvals/{}/reject"),
                labels("Document Approvals", "Pending approval", "Approve & Sign")),
        OFFER_LETTER("request an offer letter",
                ops("POST /api/myhr/document-requests/employee"),
                labels("Driver's License or State ID Copy")),
        OFFER_LETTER_COPY("find, download or sign your offer letter",
                ops("POST /api/myhr/document-requests/{}/signed-response"),
                labels("Preview", "Download")),
        ONBOARDING_UPLOAD("upload onboarding documents",
                ops("POST /api/myhr/document-requests/{}/fulfill"),
                labels("Completed document")),
        I983("submit a signed Form I-983, resubmit it after it is returned, or review, sign, approve, return or reject one",
                ops("POST /api/myhr/document-requests/i983", "POST /api/myhr/document-requests/{}/i983/resubmit",
                        "POST /api/myhr/document-requests/{}/i983/replace", "POST /api/myhr/document-requests/{}/i983/sign",
                        "POST /api/myhr/document-requests/{}/i983/approve", "POST /api/myhr/document-requests/{}/i983/return",
                        "POST /api/myhr/document-requests/{}/i983/reject"),
                labels("Immigration & Visa Support", "Signed I-983", "Sign Document", "Apply Signature",
                        "Return for correction", "Resubmit")),

        // --- Employee Management --------------------------------------------------------------------------------------
        EMPLOYEE_CREATE("add an employee or HR user (create an account)",
                ops("POST /api/myhr/accounts/hr", "POST /api/myhr/accounts/employees",
                        "POST /api/myhr/accounts/{}/welcome-email"),
                labels("Employee Management", "Create Account", "Edit email & resend")),
        EMPLOYEE_ACCOUNT("edit someone's Profile Summary, change their reporting manager, activate or deactivate an "
                + "account, promote an employee to HR, export the employee list",
                ops("PATCH /api/myhr/employees/{}/profile", "PATCH /api/myhr/employees/{}/reporting-manager",
                        "PATCH /api/myhr/employees/{}/status", "PATCH /api/myhr/employees/{}/promote-to-hr"),
                labels("Profile Summary", "Edit Profile Summary", "Save Changes", "Edit email & resend",
                        "Change Reporting Manager", "Effective Date", "Confirm Change", "Deactivate Account",
                        "Activate Account", "Reassign Employees To", "Change Role", "Promote to HR",
                        "Assign Reporting Manager", "Export PDF", "Export Excel")),
        DELEGATED_ACCESS("grant, update or use delegated organization access (directory, documents, timesheets, "
                + "payroll readiness)",
                ops("PUT /api/myhr/access/accounts/{}"),
                labels("Organization access", "View employee directory", "View released employee documents",
                        "Use document download action", "View submitted timesheets",
                        "Approve and reject submitted timesheets", "View payroll readiness",
                        "Send payroll readiness reminders", "Employee directory", "Employee documents",
                        "Payroll Readiness")),

        // --- My Profile and account -----------------------------------------------------------------------------------
        MY_SIGNATURE("add, change or remove your own signature in your profile",
                ops("POST /api/myhr/employees/me/signature", "DELETE /api/myhr/employees/me/signature"),
                labels("Use Signature", "Choose Different Signature", "Remove Signature")),
        ACCOUNT_EMAIL("change the email you sign in with",
                ops("POST /api/auth/change-email/request", "POST /api/auth/change-email/confirm",
                        "PATCH /api/auth/change-email"),
                labels("Change account email", "Send verification code", "Confirm email")),
        CHANGE_PASSWORD("change your own password, or reset a forgotten one",
                ops("PATCH /api/auth/change-password", "PATCH /api/auth/first-login/change-password",
                        "POST /api/auth/forgot-password", "POST /api/auth/verify-reset-otp", "POST /api/auth/reset-password"),
                labels("Change password", "Forgot password?", "Six-digit code")),
        NOTIFICATIONS("see notifications and mark them as read",
                ops("PATCH /api/myhr/notifications/{}/read", "PATCH /api/myhr/notifications/read-all"),
                labels("Mark all read")),

        // --- Company Admin settings, reports, audit -------------------------------------------------------------------
        ORGANIZATION_SETTINGS("organization details, payroll period, logo, authorized signature, record "
                + "retention",
                ops("PUT /api/myhr/organization-settings", "PUT /api/myhr/organization-settings/profile",
                        "POST /api/myhr/organization-settings/retention/enable",
                        "POST /api/myhr/organization-settings/retention/pause",
                        "POST /api/myhr/organization-settings/logo",
                        "PUT /api/myhr/organization-settings/authorized-signature"),
                labels("Organization Settings", "Edit Settings", "Organization Information", "Payroll & Timesheets",
                        "Organization Logo", "Edit Authorization", "Save Signatory", "Edit profile", "Record retention",
                        "Preview cleanup",
                        "Pause daily cleanup")),
        REPORTS("generate or download workforce and timesheet reports",
                ops(),
                labels("Reports")),
        AUDIT_LOG("find events in the audit history",
                ops(),
                labels("Audit History", "Clear filters", "Details")),

        // --- Knowledge Base (offered through knowledge_base_help) -----------------------------------------------------
        KNOWLEDGE_BASE("add, review, process, publish, replace, restore or retire a company policy; AI processing "
                + "permissions",
                ops("POST /api/myhr/knowledge/documents", "POST /api/myhr/knowledge/documents/{}/content-review",
                        "POST /api/myhr/knowledge/documents/{}/accept-incomplete-text",
                        "POST /api/myhr/knowledge/documents/{}/ingest", "POST /api/myhr/knowledge/documents/{}/activate",
                        "POST /api/myhr/knowledge/documents/{}/replacement",
                        "POST /api/myhr/knowledge/documents/{}/restore-version",
                        "POST /api/myhr/knowledge/documents/{}/revoke",
                        "POST /api/myhr/knowledge/external-processing/organization/approve",
                        "POST /api/myhr/knowledge/external-processing/organization/replace",
                        "POST /api/myhr/knowledge/external-processing/organization/revoke",
                        "POST /api/myhr/knowledge/external-processing/documents/{}/exclude",
                        "POST /api/myhr/knowledge/external-processing/documents/{}/exclusion/revoke"),
                labels("Add policy", "Review extracted content", "Include flagged text", "Do not approve",
                        "Accept incomplete text", "Process for AI Search", "Publish policy", "Replace file",
                        "Approve replacement", "Restore for review", "Retire policy", "Enable automatic coverage",
                        "Revoke organization approval", "Exclude from Claude"));

        final String summary;
        final List<String> operations;
        final List<String> labels;

        Topic(String summary, List<String> operations, List<String> labels) {
            this.summary = summary;
            this.operations = operations;
            this.labels = labels;
        }

        /** Knowledge Base management has its own tool (knowledge_base_help); every other topic is a workflow_help topic. */
        boolean offeredAsWorkflowHelp() {
            return this != KNOWLEDGE_BASE;
        }
    }

    private static List<String> ops(String... operations) {
        return List.of(operations);
    }

    /** Page labels as users see them; the coverage test finds each one in the frontend source. */
    private static List<String> labels(String... labels) {
        return List.of(labels);
    }

    /** EmployeeManagementService.updateProfile and the Edit Profile Summary dialog on Employee Management (Company Admin). */
    private static final String PROFILE_SUMMARY_EDIT = "To correct someone's Profile Summary, open their details and "
            + "choose Edit next to Profile Summary. In Edit Profile Summary change any of Personal Email (where notifications "
            + "go; their sign-in email does not change), Phone Number (country code and exactly 10 digits), Employment Type, "
            + "Start Date, Street Address, City, State (letters and spaces only) and ZIP Code (a 5-digit ZIP or 6-digit PIN "
            + "code), then choose Save Changes. Only the fields you change are checked and saved; the change is recorded in "
            + "Audit History and the person gets a notification naming the fields that changed. Until the person first "
            + "signs in, Personal Email can't be changed here: use Edit email & resend. This works for HR and Employee "
            + "accounts in your organization.";

    static Optional<Topic> find(String name) {
        return Arrays.stream(Topic.values()).filter(topic -> topic.name().equals(name)).findFirst();
    }

    static List<String> offeredTopicNames() {
        return Arrays.stream(Topic.values()).filter(Topic::offeredAsWorkflowHelp).map(Enum::name).toList();
    }

    /** "TOPIC = summary; ..." for every offered topic: the model's only description of what guidance exists. */
    static String topicDescriptions() {
        return Arrays.stream(Topic.values()).filter(Topic::offeredAsWorkflowHelp)
                .map(topic -> topic.name() + " = " + topic.summary).collect(Collectors.joining("; "));
    }

    static String guidance(String name, UserRole role) {
        return find(name).map(topic -> guidance(topic, role)).orElse(null);
    }

    /**
     * The request forms behind each topic: the DTOs Waypoint's controllers validate with {@code @Valid}. Their Bean
     * Validation annotations ARE the application's field rules, so the rules below are read from them on every call and
     * cannot drift from what Waypoint enforces. Only the mapping from a topic to its forms lives here.
     */
    // Built on first use: Topic's own initialization calls this class, so an eager EnumMap would see no constants.
    private static final class Forms {
        static final java.util.Map<Topic, List<Class<?>>> BY_TOPIC = formsByTopic();
    }

    private static java.util.Map<Topic, List<Class<?>>> formsByTopic() {
        java.util.Map<Topic, List<Class<?>>> forms = new java.util.EnumMap<>(Topic.class);
        List<Class<?>> timesheet = List.of(com.waypoint.dto.myhr.TimesheetUpsertRequest.class);
        forms.put(Topic.TIMESHEET_ENTRY, timesheet);
        forms.put(Topic.TIMESHEET_UPLOAD, timesheet);
        forms.put(Topic.TIMESHEET_CORRECTION, timesheet);
        forms.put(Topic.TIMESHEET_REJECTED, timesheet);
        forms.put(Topic.TIMESHEET_REVIEW, List.of(com.waypoint.dto.myhr.TimesheetReviewRequest.class));
        forms.put(Topic.PROFILE_CHANGE, List.of(com.waypoint.dto.myhr.CreateProfileChangeRequestRequest.class));
        forms.put(Topic.PROFILE_CHANGE_REVIEW, List.of(com.waypoint.dto.myhr.ProfileChangeDecisionRequest.class));
        forms.put(Topic.DOCUMENT_REQUEST, List.of(com.waypoint.dto.myhr.EmployeeDocumentRequestCreateRequest.class,
                com.waypoint.dto.myhr.DocumentRequestCreateRequest.class));
        forms.put(Topic.DOCUMENT_PREPARE, List.of(com.waypoint.dto.myhr.DocumentRequestCreateRequest.class));
        forms.put(Topic.DOCUMENT_APPROVAL, List.of(com.waypoint.dto.myhr.DocumentRequestRejectRequest.class,
                com.waypoint.dto.myhr.OfferLetterApprovalSubmitRequest.class));
        forms.put(Topic.OFFER_LETTER, List.of(com.waypoint.dto.myhr.OfferLetterApprovalSubmitRequest.class));
        forms.put(Topic.EMPLOYEE_CREATE, List.of(com.waypoint.dto.myhr.CreateEmployeeAccountRequest.class,
                com.waypoint.dto.myhr.CreateHrAccountRequest.class));
        forms.put(Topic.EMPLOYEE_ACCOUNT, List.of(com.waypoint.dto.myhr.UpdateEmployeeProfileRequest.class,
                com.waypoint.dto.myhr.UpdateEmployeeAccountStatusRequest.class,
                com.waypoint.dto.myhr.ChangeReportingManagerRequest.class));
        forms.put(Topic.DELEGATED_ACCESS, List.of(OrganizationAccessService.Update.class));
        forms.put(Topic.MY_SIGNATURE, List.of(com.waypoint.dto.myhr.UpdateAuthorizedSignatureRequest.class));
        forms.put(Topic.ACCOUNT_EMAIL, List.of(com.waypoint.dto.auth.ChangeAccountEmailRequest.class));
        forms.put(Topic.CHANGE_PASSWORD, List.of(com.waypoint.dto.auth.ChangePasswordRequest.class));
        forms.put(Topic.ORGANIZATION_SETTINGS, List.of(com.waypoint.dto.myhr.UpdateOrganizationSettingsRequest.class));
        return forms;
    }

    /** The field rules Waypoint validates for this topic's forms, read from the code; null when the topic has no form. */
    static String formRules(String name) {
        java.util.Optional<Topic> topic = find(name);
        List<Class<?>> forms = topic.map(Forms.BY_TOPIC::get).orElse(null);
        if (forms == null || forms.isEmpty()) return null;
        StringBuilder out = new StringBuilder("Field rules Waypoint validates when this is submitted (read from the "
                + "application's own request validation; a field not marked required is optional):");
        java.util.Set<Class<?>> seen = new java.util.HashSet<>();
        for (Class<?> form : forms) describeForm(form, "", out, seen);
        return out.toString();
    }

    private static void describeForm(Class<?> form, String prefix, StringBuilder out, java.util.Set<Class<?>> seen) {
        if (!seen.add(form) || seen.size() > 12) return;
        for (java.lang.reflect.Field field : form.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            List<String> rules = new java.util.ArrayList<>();
            boolean required = false;
            for (java.lang.annotation.Annotation annotation : field.getAnnotations()) {
                String type = annotation.annotationType().getSimpleName();
                if (!annotation.annotationType().getPackageName().startsWith("jakarta.validation")) continue;
                if (type.equals("Valid")) continue;
                if (type.equals("NotNull") || type.equals("NotBlank") || type.equals("NotEmpty")) required = true;
                String message = constraintMessage(annotation);
                if (message != null) rules.add(message);
            }
            Class<?> type = field.getType();
            Class<?> element = elementType(field);
            Class<?> valueType = element != null ? element : type;
            Class<?> key = keyEnum(field);
            if (key != null) {
                rules.add("keyed by one of " + java.util.Arrays.stream(key.getEnumConstants()).map(WaviWorkflowGuide::inWords)
                        .collect(Collectors.joining(", ")));
            }
            String pageSet = PAGE_SET_FIELDS.get(form.getSimpleName() + "." + field.getName());
            if (pageSet != null) {
                out.append("\n- ").append(prefix).append(pageSet);
                continue;
            }
            if (valueType.isEnum()) {
                rules.add("one of " + java.util.Arrays.stream(valueType.getEnumConstants()).map(WaviWorkflowGuide::inWords)
                        .collect(Collectors.joining(", ")));
            }
            if (rules.isEmpty() && !required && !isForm(valueType)) continue;
            out.append("\n- ").append(prefix).append(fieldWords(field.getName())).append(required ? " (required)" : " (optional)");
            if (!rules.isEmpty()) out.append(": ").append(String.join("; ", new java.util.LinkedHashSet<>(rules)));
            if (isForm(valueType)) describeForm(valueType, prefix + words(field.getName()) + " > ", out, seen);
        }
    }

    /** The annotation's own message when the code gives one, else its limits in words. */
    private static String constraintMessage(java.lang.annotation.Annotation annotation) {
        java.util.Map<String, Object> values = new java.util.LinkedHashMap<>();
        for (java.lang.reflect.Method method : annotation.annotationType().getDeclaredMethods()) {
            try {
                values.put(method.getName(), method.invoke(annotation));
            } catch (ReflectiveOperationException unreadable) {
                // not a readable attribute
            }
        }
        Object message = values.get("message");
        if (message instanceof String text && !text.isBlank() && !text.startsWith("{")) return text;
        String type = annotation.annotationType().getSimpleName();
        return switch (type) {
            case "Size" -> sizeWords(values.get("min"), values.get("max"));
            case "Min", "DecimalMin" -> "at least " + values.get("value");
            case "Max", "DecimalMax" -> "at most " + values.get("value");
            case "Email" -> "a valid email address";
            case "Past" -> "a date in the past";
            case "PastOrPresent" -> "today or earlier";
            case "Future" -> "a date in the future";
            case "FutureOrPresent" -> "today or later";
            case "Positive" -> "greater than 0";
            case "PositiveOrZero" -> "0 or more";
            case "Pattern" -> "must match the required format";
            default -> null;
        };
    }

    private static String sizeWords(Object min, Object max) {
        int low = min instanceof Integer value ? value : 0;
        int high = max instanceof Integer value ? value : Integer.MAX_VALUE;
        if (low > 0 && high < Integer.MAX_VALUE) return "between " + low + " and " + high + " characters or items";
        if (high < Integer.MAX_VALUE) return "at most " + high + " characters or items";
        return low > 0 ? "at least " + low + " characters or items" : null;
    }

    /** The element of a collection, or the value of a map; null for anything else. */
    private static Class<?> elementType(java.lang.reflect.Field field) {
        boolean collection = java.util.Collection.class.isAssignableFrom(field.getType());
        boolean map = java.util.Map.class.isAssignableFrom(field.getType());
        if (!collection && !map) return null;
        if (field.getGenericType() instanceof java.lang.reflect.ParameterizedType generic) {
            java.lang.reflect.Type[] arguments = generic.getActualTypeArguments();
            java.lang.reflect.Type value = arguments[arguments.length - 1];
            if (value instanceof Class<?> element) return element;
            if (value instanceof java.lang.reflect.ParameterizedType nested && nested.getRawType() instanceof Class<?> raw) return raw;
        }
        return null;
    }

    /** The enum keys of a map field ("which permission"), or null. */
    private static Class<?> keyEnum(java.lang.reflect.Field field) {
        if (java.util.Map.class.isAssignableFrom(field.getType())
                && field.getGenericType() instanceof java.lang.reflect.ParameterizedType generic
                && generic.getActualTypeArguments()[0] instanceof Class<?> key && key.isEnum()) return key;
        return null;
    }

    private static boolean isForm(Class<?> type) {
        return type.getPackageName().startsWith("com.waypoint") && !type.isEnum();
    }

    /** "periodStartDate" -> "period start date". */
    private static String words(String name) {
        return name.replaceAll("([a-z0-9])([A-Z])", "$1 $2").toLowerCase(java.util.Locale.ROOT);
    }

    /** A field as the page names what it holds: "supportingDocumentIds" -> "supporting documents" (files, not identifiers). */
    private static String fieldWords(String name) {
        return words(name).replaceAll(" ids$", "s").replaceAll(" id$", "");
    }

    /** A value of one of Waypoint's types in words, as the pages show it: "SICK_LEAVE" -> "Sick leave". */
    private static String inWords(Object value) {
        String lower = String.valueOf(value).toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
        return lower.isEmpty() ? lower : Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }

    /**
     * Fields a page sets for the user from the button they choose, said as that choice: the record states behind them
     * are not something the user enters.
     */
    private static final java.util.Map<String, String> PAGE_SET_FIELDS = java.util.Map.of(
            "TimesheetUpsertRequest.status", "how it is saved: Save draft keeps it as a draft, Submit timesheet sends "
                    + "it to your reporting manager for review",
            "TimesheetReviewRequest.status", "decision (required): Approve, or Reject Timesheet with a reason",
            // ProfileChangeRequestService.reject refuses a blank reason ("Rejection reason is required"); the page marks it.
            "ProfileChangeDecisionRequest.processingComment", "processing comment: optional when you apply the change, "
                    + "required when you reject it (Reason for rejection); at most 1000 characters");

    /**
     * How a topic works for the role a question is ABOUT, which need not be the asker's: the same catalog text, labelled
     * with whose workflow it is. It describes the application; it grants nothing and says nothing about any record, so
     * the asker's own permissions are unaffected. {@code about} is EMPLOYEE, HR, COMPANY_ADMIN or ALL.
     */
    static String guidanceAbout(String name, String about, UserRole asker) {
        java.util.Optional<Topic> topic = find(name);
        if (topic.isEmpty() || asker == null) return null;
        List<UserRole> roles = "ALL".equals(about) ? List.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN)
                : List.of(UserRole.valueOf(about));
        StringBuilder out = new StringBuilder();
        for (UserRole role : roles) {
            String text = guidance(topic.get(), role);
            if (text == null) continue;
            if (!out.isEmpty()) out.append("\n\n");
            out.append("For ").append(label(role)).append(role == asker ? " (the signed-in user's role)" : "")
                    .append(": ").append(text);
        }
        if (out.isEmpty()) return null;
        if (roles.size() > 1 || roles.getFirst() != asker) {
            out.append("\n\n(This describes how Waypoint works for those roles. It does not change what the signed-in "
                    + "user, a ").append(label(asker)).append(", can do or see.)");
        }
        return out.toString();
    }

    private static String label(UserRole role) {
        return switch (role) {
            case EMPLOYEE -> "an Employee";
            case HR -> "HR";
            case COMPANY_ADMIN -> "a Company Admin";
            default -> role.name();
        };
    }

    /** The topic's guidance for this role; null only for a role outside My HR. */
    static String guidance(Topic topic, UserRole role) {
        if (role != UserRole.EMPLOYEE && role != UserRole.HR && role != UserRole.COMPANY_ADMIN) return null;
        boolean employee = role == UserRole.EMPLOYEE;
        boolean hr = role == UserRole.HR;
        boolean admin = role == UserRole.COMPANY_ADMIN;
        // HR reach their own timesheets through Timesheets and its My Timesheets tab; an employee's only timesheet page
        // is called Timesheets here, a wording Waypoint's own tests hold the guide to.
        String openTimesheets = "Open Timesheets" + (employee ? "" : ", stay on the My Timesheets tab,");
        // HR's own requests and the ones sent to employees are under My requests, with a For myself / From employees switch.
        String hrForMyself = "Open Request Documents, choose My requests (For myself) and choose Request for myself";
        String hrFromEmployees = "choose My requests (From employees) and choose Request from employee";
        return switch (topic) {
            // Existing topics keep their verified wording; corrections and missing facts are added to it.
            case TIMESHEET_ENTRY -> admin
                    ? "Company Admin accounts can review timesheets but can't submit one. Open Timesheets to review "
                    + "submissions across the organization."
                    : openTimesheets
                    + " and choose Enter Timesheet, then Start entry. Upload your timesheet document or enter hours "
                    + "manually, with one of three entry methods. Upload Timesheet Document: pick the Document date format (MM/DD/YYYY or DD/MM/YYYY) and upload a PDF, "
                    + "Excel, Word, CSV, text file or image, up to 5 MB each; select several files to combine their "
                    + "hours into one timesheet. The dates and hours are filled in for you to check. Enter Hours "
                    + "Manually: choose Enter manually and log each day's hours yourself. Fill blank weekdays: choose "
                    + "Choose dates for one-tap fill and your dates (a past period too); 8 hours are added to each blank "
                    + "weekday, while weekends, future dates, existing hours, leave and approved entries are skipped, so "
                    + "review the suggestions. Then go through Dates, Hours and Review: pick the period, check each "
                    + "day's hours and entry type, and review it. A supporting timesheet document is required before "
                    + "you can submit (Submit timesheet); until then save a draft (Save draft) and resume it later from "
                    + "Saved drafts. Once submitted, the timesheet goes to your reporting manager for review, and "
                    + "Submitted Timesheets shows its status. A period covers at most 31 days, each day takes 0 to 24 "
                    + "hours, and you need an active reporting manager to submit. Delete draft removes a saved draft "
                    + "(only drafts can be deleted). If you leave before submitting, Save your timesheet progress? offers "
                    + "Keep editing, Leave without saving or Save draft and leave.";
            case TIMESHEET_UPLOAD -> MyHrConversationIntents.TIMESHEET_UPLOAD_HELP;
            case TIMESHEET_CORRECTION -> admin
                    ? "Company Admin accounts don't correct timesheets themselves. To have hours corrected, reject the "
                    + "submitted timesheet with a reason on Timesheets; the employee can then correct the hours and "
                    + "resubmit it."
                    : "On Timesheets" + (employee ? "" : " (My Timesheets tab)") + ": a draft can be changed from "
                    + "Enter Timesheet until you submit it. If a timesheet was rejected, review the feedback, correct "
                    + "the hours and resubmit it. To correct hours you already submitted, enter the same dates again; "
                    + "Waypoint asks you to confirm the re-edit and requires a reason for change and the approved "
                    + "changed timesheet. Approved hours are read-only and can't be edited directly: open the approved "
                    + "period (or choose its dates in Enter Timesheet), choose Request correction and then Confirm "
                    + "correction, enter the corrected hours with a Reason for change (required), and choose Submit "
                    + "correction for review. A correction can't be saved as a draft; it goes for review. Days outside "
                    + "the corrected range keep their hours.";
            case TIMESHEET_REVIEW -> employee
                    ? "By default, Employees don't review timesheets; your reporting manager reviews the timesheets you "
                    + "submit, and Submitted Timesheets on Timesheets shows the status of each one. If a Company Admin "
                    + "has granted you Approve and reject submitted timesheets through Delegated Access, open Delegated "
                    + "Access and choose Timesheets to review submitted timesheets within your granted scope: choose Review "
                    + "on a submitted timesheet, then Approve it, or enter a Review note and choose Reject."
                    : (admin
                    ? "Open Timesheets to see submitted timesheets across the organization."
                    : "Open Timesheets and select the Team Timesheets tab to see your active direct reports' "
                    + "submissions; if you also hold delegated timesheet review access, open Delegated Access and choose "
                    + "Timesheets to review submissions in your granted scope.")
                    + " Only SUBMITTED timesheets can be approved or rejected, and rejecting one requires a reason so "
                    + "the employee can correct and resubmit it."
                    + " Open a submission (View details) to check the hours and the supporting document, then "
                    + "choose Approve, or choose Reject, enter the Reason for Rejection in Reject Timesheet and choose "
                    + "Confirm Rejection." + (admin ? "" : " On Delegated Access, choose Review on a submitted timesheet: "
                    + "Approve it, or enter a Review note and choose Reject.") + " Approval needs the "
                    + "supporting document attached to that employee's timesheet; if the employee name on the document "
                    + "could not be verified, confirm the manual review and enter a Review note before approving. The "
                    + "employee is notified, and so is their reporting manager when someone else reviewed it.";
            case PROFILE_CHANGE -> admin
                    ? "Company Admin accounts don't have an employee profile to change through Profile Change Requests. "
                    + "Open Profile Change Requests to review employees' and HR's requests and approve or reject them."
                    : "Open Profile Change Requests and submit a request: choose the Request a Change "
                    + (employee ? "" : "card, then the Request a Change ") + "button, and in Request a Profile Change "
                    + "pick the Field Name (name, personal email, phone number, address, designation, employment type "
                    + "or start date), enter the requested value and, optionally, a Reason for Request, then choose "
                    + "Submit Request. Your profile is updated once the request is approved. You can have one pending "
                    + "request per field, and Request History shows each of your requests with its status."
                    + (employee ? "" : " You also review employees' profile change requests on the same page, under "
                    + "Assigned Requests.")
                    + " Your reporting manager reviews it, and a Company Admin can too.";
            case OFFER_LETTER -> admin
                    ? "Company Admin accounts don't request offer letters for themselves. An employee requests one "
                    + "from their own Document Requests page with a reason and the six required "
                    + "onboarding documents: Resume, Work Authorization Copy, Passport Copy (complete pages), I-94, "
                    + "Driver's License or State ID Copy and SSN Copy. Offer letters prepared by HR "
                    + "wait for your approval in Document Approvals; approving one allows it to be sent to the "
                    + "employee. To ask an employee for documents, use Request Documents and choose Request from "
                    + "employee."
                    : (employee ? "Open Document Requests and choose Request a document" : hrForMyself)
                    + ", then select Offer Letter. Add a reason and attach the six required onboarding documents: "
                    + "Resume, Work Authorization Copy, Passport Copy (complete pages), I-94, Driver's License or State "
                    + "ID Copy and SSN Copy. The request goes to your reporting manager. Once the letter is prepared and "
                    + "approved by a Company Admin, you'll be asked to sign it and return it in Waypoint. You can track "
                    + "the request on " + (employee ? "Document Requests" : "Request Documents") + "."
                    + (employee ? "" : " To prepare an offer letter an employee requested, open their request in "
                    + "Request Documents; a Company Admin must approve it before it can be sent.");
            case DOCUMENT_REQUEST -> admin
                    ? "Company Admin accounts don't request documents for themselves. Use Request Documents and choose "
                    + "Request from employee to request documents from an employee, and Document Approvals to approve "
                    + "documents prepared by HR before they're sent. In Request from employee you can pick any active HR "
                    + "user or employee, the category, priority, an optional required-by date, the documents and "
                    + "instructions, then Continue and Send; they are notified and upload the files."
                    : employee
                    ? "Open Document Requests and choose Request a document. Select the document type (its Document "
                    + "Category, then Document type), give a Reason and, optionally, a Required by date, follow the "
                    + "instructions shown for that type, then choose Send request. The request goes to your reporting manager, and you "
                    + "can track it on Document Requests. The types are grouped by category: offer letter, employment "
                    + "verification, experience and relieving letter, salary verification, LCA, PERM, I-140, signed "
                    + "I-983 and other."
                    : hrForMyself + " to request a document for yourself, or "
                    + hrFromEmployees + " to request documents from an employee. Select the document type and follow "
                    + "the instructions shown for it. Request for myself goes to your reporting manager; Request from "
                    + "employee lets you pick one of your direct reports, the category, priority, an optional "
                    + "required-by date, the documents and instructions, then Continue and Send.";
            case DOCUMENT_APPROVAL -> admin
                    ? "Open Document Approvals and choose Review Document on the pending one. Review the document HR "
                    + "submitted for the employee, then choose Approve "
                    + "Document (or Approve Offer Letter). Approval lets HR send it to the employee; rejecting it requires "
                    + "a reason and returns it to HR for correction. The list can show Pending approval, Approved, "
                    + "Rejected or All. A document that carries the company's authorized signature can only be approved "
                    + "or rejected by the signatory Company Admin; for them the button is Approve & Sign, which stamps "
                    + "their profile signature onto the approved copy."
                    : employee
                    ? "Employees cannot approve document requests. HR prepares the requested document, and a Company Admin "
                    + "reviews and approves it before HR can send it to you."
                    : "Open Request Documents and prepare the employee's document. Submit it for Company Admin approval; "
                    + "after it is approved, you can send it to the employee. If a Company Admin rejects it, the reason "
                    + "is shown on the request: correct it and choose Resubmit for Approval; once it is approved, choose "
                    + "Send to Employee.";
            // The reviewer's reason and the hours are only on the timesheet; respond() adds the looked-up status.
            case TIMESHEET_REJECTED -> admin
                    ? "Company Admin accounts don't submit timesheets, so there's no timesheet of yours to resubmit. "
                    + "Open Timesheets to see submitted timesheets across the organization with their status; an "
                    + "employee whose timesheet was rejected corrects and resubmits it from their own Timesheets page."
                    : "I can't see the reviewer's reason or your hours; those are on the timesheet itself. "
                    + openTimesheets + " and choose Submitted "
                    + "Timesheets: a rejected period shows the reviewer's reason. Choose Revise & Resubmit (or Resubmit "
                    + "on that period) to load its hours, correct them, enter a reason for change and attach your "
                    + "approved changed timesheet as the supporting document, then submit it again to your reporting "
                    + "manager.";
            // Where things already are. Statuses come from the page itself, never from the assistant.
            case TIMESHEET_STATUS -> admin
                    ? "Company Admin accounts don't submit timesheets. Open Timesheets to see each submitted timesheet "
                    + "across the organization with its status."
                    : openTimesheets + " and choose Submitted "
                    + "Timesheets (View history): each period you've submitted is listed with its status and the reporting "
                    + "manager it went to. If a period was rejected, open it to see the reason and resubmit it. View Hours "
                    + "(Explore hours) shows your Hours overview: your recorded hours for a month, day by day, with each "
                    + "day's approval status; drafts are not included."
                    + (employee ? "" : " Your direct reports' submissions are on the Team Timesheets tab.")
                    + " You can also ask me \"What is my timesheet status?\" for your most recent timesheet."
                    + " Download as PDF saves a timesheet or a period as a PDF.";
            case DOCUMENT_REQUEST_STATUS -> admin
                    ? "Open Request Documents: each request is listed with its status (" + DOCUMENT_STATUSES + "), "
                    + "and you can filter by status. Open a request for its details. Documents prepared by HR that "
                    + "wait for your approval are in Document Approvals."
                    : employee
                    ? "Open Document Requests: each request is listed with its status (" + DOCUMENT_STATUSES + "), "
                    + "and you can filter by status. Open a request to see its details and any document that's ready "
                    + "for you."
                    : "Open Request Documents and choose My requests to see the documents you requested for yourself or "
                    + "from employees, each with its status (" + DOCUMENT_STATUSES + "). Requests sent to you are "
                    + "under Received requests. Open a request for its details.";
            case ONBOARDING_UPLOAD -> employee
                    ? "Onboarding documents are uploaded in Document Requests, not in your profile. If HR has asked you "
                    + "for documents, open that request in Document Requests and upload the file there (choose it under "
                    + "Completed document and choose Send). When you request your offer letter (Request a document, then "
                    + "Offer Letter), you attach the six required onboarding documents: Resume, Work Authorization Copy, "
                    + "Passport Copy (complete pages), I-94, Driver's License or State ID Copy and SSN Copy."
                    : "To collect onboarding documents from an employee, open Request Documents and "
                    + (admin ? "choose Request from employee" : hrFromEmployees)
                    + "; the employee uploads them in their Document Requests."
                    + (admin ? "" : " If a document request has been sent to you, open it in Request Documents "
                    + "(Received requests) and upload the file there under Completed document.");
            case OFFER_LETTER_COPY -> admin
                    ? "Company Admin accounts don't receive offer letters in Waypoint. An offer letter you approved is "
                    + "on the employee's request in Request Documents, where you can preview or download it."
                    : "Open " + (employee ? "Document Requests" : "Request Documents, choose My requests,")
                    + " and open your Offer Letter request. Once your letter has been prepared and approved, it appears "
                    + "there with Preview and Download buttons, and you sign it there if it's awaiting your signature; "
                    + "after both signatures it's shown as the complete offer letter. If no letter is shown yet, it "
                    + "hasn't been approved and sent to you.";
            case EMPLOYEE_CREATE -> employee
                    ? "Employees can't add people to Waypoint. HR creates employee accounts, and a Company Admin creates "
                    + "HR and employee accounts; ask HR if someone new needs to be added."
                    : (admin ? "Only a Company Admin can create HR accounts; HR users can create Employee accounts only. "
                    : "HR users can create Employee accounts only; an HR account can be created only by a Company Admin. ")
                    + "Open Employee Management and choose Create Account. " + (admin
                    ? "Choose the Role (HR or Employee), then enter "
                    : "Enter ")
                    + "the first and last name, personal email, phone number, designation, employment type, start date "
                    + "and address, and choose the Reporting Manager (required" + (admin ? " for both roles" : "")
                    + "), then choose Continue, check Account Setup / Review and create the account (Create Account). "
                    + "Every field on the form is required. Waypoint generates the login ID and a temporary password and emails "
                    + "the sign-in details to the personal email (the page tells you if the email could not be "
                    + "delivered); the new user must change the password at first sign-in. Until they do, you can open "
                    + "their record in Employee Management and choose Edit email & resend to correct the email or "
                    + "send new sign-in details" + (admin ? "" : " (for employee accounts you created)")
                    + "; the login ID stays the same and the old temporary password stops working. Company Admin "
                    + "accounts can't be created in Waypoint.";
            case PROFILE_CHANGE_REVIEW -> employee
                    ? "Employees don't review profile change requests. Your own requests are reviewed by your reporting "
                    + "manager or a Company Admin, and Profile Change Requests shows the status of each one."
                    : "Open Profile Change Requests"
                    + (admin ? " and, under Organization Requests (every request in the organization),"
                    : ", choose Assigned Requests (the ones assigned to you) and")
                    + " select a pending request to review it (Review Request)"
                    + ". Choose Apply Change to update the profile, or Reject Request to decline it; you'll confirm the "
                    + "decision before it's saved: Confirm Change applies it, and a rejection needs the Reason for "
                    + "rejection before Confirm Rejection." + (admin ? "" : " Your own requests on the same page are reviewed by "
                    + "someone else.") + " If the profile value changed after the request was made, Apply Change is "
                    + "refused; reject it and ask for a new request.";
            case ORGANIZATION_SETTINGS -> admin
                    ? "Open Organization Settings and choose Edit Settings. The payroll period is under Payroll & "
                    + "Timesheets; organization details are under Organization Information. Review your changes and "
                    + "choose Save. The Payroll Period (weekly, biweekly or monthly) sets timesheet and payroll "
                    + "readiness periods, and Organization Logo uploads the logo. Authorized Signature: choose Edit "
                    + "Authorization, enter the Authorized Signatory Name, Title and Effective Date, keep it active and "
                    + "choose Save Signatory - saving makes you the signatory and uses your own profile signature, which "
                    + "signs I-983 forms and documents that carry the company signature. Organization Settings has no "
                    + "email or sender settings. Record retention: choose Preview cleanup to see how "
                    + "many old records are eligible (timesheets and their attachments after 6 months, document "
                    + "requests and other HR files after 1 year). Enabling it permanently deletes them and then cleans "
                    + "up daily, so it asks you to confirm the counts first; Pause daily cleanup stops it but doesn't "
                    + "restore deleted records. Your admin name and the organization's name, code and email can also be "
                    + "changed with Edit profile on your own profile page."
                    : "Only a Company Admin can change organization settings, including how often payroll runs, in "
                    + "Organization Settings. Ask your Company Admin if a setting needs to change.";
            // The Knowledge Base page's own steps (KnowledgeBasePage, AiProcessingPermissions); each step only works
            // while it is switched on there.
            case KNOWLEDGE_BASE -> employee
                    ? "Company policies are managed by HR and Company Admin in the Knowledge Base, which isn't available "
                    + "to Employee accounts. You can ask me policy questions; I answer only from the approved policies "
                    + "you're allowed to see."
                    : "Open Knowledge Base. To add a policy, choose Add policy, enter its title, choose the file (PDF, "
                    + "DOCX, XLSX, TXT or Markdown, up to 5 MB) and who may see it - Company-wide (all employees) or HR "
                    + "and administrators only - then choose Add policy. If content inspection flags the file (hidden "
                    + "text or comments, instruction-like wording, invisible characters or pages without text), choose "
                    + "Review extracted content and decide Include flagged text, or Do not approve and replace the "
                    + "file; for pages without text, Accept incomplete text if the missing pages don't matter. Next "
                    + "choose Process for AI Search to index it (Retry processing after a failure) and, once it is "
                    + "processed, Publish policy; only a published policy is used for answers. To update one, choose "
                    + "Replace file and Approve replacement (the current version keeps serving until the new one is "
                    + "published); Restore for review brings back an earlier version; Retire policy stops a policy "
                    + "being used. Only the steps switched on for your organization show their buttons."
                    + (admin ? " AI Processing Permissions (Company Admin only) decide whether published company-wide "
                    + "policy excerpts may be sent to Claude: per-version approval, or Enable automatic coverage with an "
                    + "approval reference; Revoke organization approval stops it, and Exclude from Claude keeps one "
                    + "policy out. HR-only and private policies are never sent."
                    : " AI processing permissions for policies are managed by the Company Admin.");
            // The Reports page's own choices (ReportsPage): its two reports, their scopes, filters and downloads.
            case REPORTS -> employee
                    ? "Reports are available to HR and Company Admin accounts, not to Employee accounts. You can ask me "
                    + "about your own timesheets and hours."
                    : "Open Reports and choose Workforce Overview (headcount, designations and reporting structure for "
                    + "your scope) or Timesheet Report: choose Run Report on its card. For a timesheet report, choose the Report Scope ("
                    + (admin ? "Organization, Reporting Manager or Individual Employee"
                            : "My HR Scope, My Reporting Assignments or Individual Employee")
                    + ") and the period, and optionally a Status (Submitted, Approved, Rejected or Draft), an Issue / "
                    + "Exception (Rejected, Submitted corrections, Pending approval > 3 days or Zero recorded hours) and "
                    + "a Sort Order, then choose Generate Report. Reports are calculated from existing timesheet data "
                    + "only. A generated report can be downloaded: the timesheet report as Excel, and reports through "
                    + "Download as PDF or CSV.";
            // The Audit History page's own filters and columns (AuditHistoryPage), Company Admin only.
            case AUDIT_LOG -> admin
                    ? "Open Audit History. Narrow it by category, action and a From and To date, or search by person, "
                    + "record or description; Clear filters resets them. Each event shows when it happened, who performed "
                    + "it and their role, the record, the change and its outcome; open Details (View Details) to see the "
                    + "values before and after."
                    : "Audit History is available to Company Admin accounts only.";
            // The Change password page reached from the profile menu (MyHrRegularChangePasswordPage) and its rules.
            case CHANGE_PASSWORD -> "Open your profile menu (your name at the top of Waypoint) and choose Change "
                    + "password. Enter your Current Password, a New Password of at least 8 characters that is different "
                    + "from the current one, and the same password again in Confirm New Password, then choose Change "
                    + "password. At your first sign-in with a temporary password, Waypoint asks you to set a new "
                    + "password before you continue. If you forgot your password, choose Forgot password? on the My HR "
                    + "sign-in page, enter your email address, enter the six-digit code emailed to you (it expires in 10 "
                    + "minutes and works once) and set a new password.";

            // --- Operations the catalog did not cover before ------------------------------------------------------
            case PAYROLL_READINESS -> employee
                    ? "Payroll Readiness is available to HR and Company Admin accounts, and to employees a Company Admin "
                    + "has given payroll readiness access: it then appears in their menu. With View payroll readiness it "
                    + "lists the people that access covers, with the same readiness statuses; sending reminders from it "
                    + "needs Send payroll readiness reminders. Your own part is to submit complete "
                    + "timesheets for the payroll period before the cutoff; you may receive a reminder notification "
                    + "when a timesheet is missing, incomplete or needs correction."
                    : "Open Payroll Readiness and choose the Payroll Month and Payroll Year. Everyone in your scope ("
                    + (admin ? "the organization" : "you and your direct reports") + ") is listed with a readiness "
                    + "status - Missing, Incomplete, Month Submitted, Partially Approved, Correction Required or Ready - "
                    + "and the payroll cutoff. Filter by status or search by employee or manager. To remind people, "
                    + "select them and choose Send to selected, or Send to matching filters for everyone the filters "
                    + "match (or Send Reminder for one person); people who have submitted every required workday are "
                    + "skipped. Reminders arrive as notifications. Download exports the "
                    + "current page with the applied filters. The organization's payroll period is set in Organization "
                    + "Settings by the Company Admin.";
            case DOCUMENT_RESPOND -> employee
                    ? "Open Document Requests and open the request. If someone asked you for a document, choose the "
                    + "file under Completed document and choose Send; the request is completed and the requester is "
                    + "notified. If a document was sent to you for signature, choose Review & Sign, sign it and submit "
                    + "it (or upload a signed copy); HR then reviews your response. Rejecting a request is done by HR or "
                    + "a Company Admin."
                    : "Open Request Documents" + (hr ? ", Received requests," : "") + " and open the pending request"
                    + (admin ? " (you can act on any pending request in the organization)" : " assigned to you") + ". "
                    + "To supply a requested document, choose the file under Completed document and send it with the "
                    + "pre-filled email (Send to Employee); the requester is notified. For a letter an employee asked "
                    + "you to prepare, see preparing documents. If you can't complete it, choose Reject request and "
                    + "give a reason (up to 1000 characters); the requester is notified with it."
                    + (hr ? " If a document was sent to you for signature, choose Review & Sign on your own request." : "");
            case DOCUMENT_PREPARE -> employee
                    ? "Employees don't prepare documents. Your reporting manager prepares the document you request, a "
                    + "Company Admin approves it, and then it is sent to you in Document Requests."
                    : "Open Request Documents" + (hr ? ", Received requests," : "") + " and open the employee's request. "
                    + "For an offer letter, employment verification, experience and relieving letter, salary "
                    + "verification or other document choose its Prepare button (for example Prepare Offer Letter) and "
                    + "build it from the saved template; for an LCA, PERM or I-140, upload the document instead. "
                    + (admin
                    ? "As a Company Admin you send it directly, without a separate approval: send it with the "
                    + "pre-filled email (Send to Employee, or Send Offer Letter for an offer letter)."
                    : "Choose Submit for Admin Approval; a Company Admin approves or rejects it in Document Approvals. "
                    + "An employment verification, experience and relieving letter or salary verification carries the "
                    + "Company Admin's signature, so its button is Submit for Signature, and Waypoint refuses it until "
                    + "that Company Admin has saved a signature in their My HR Profile. "
                    + "If it is rejected, correct it and choose Resubmit for Approval. Once it is approved, choose Send "
                    + "to Employee (Send Offer Letter for an offer letter): review and edit the pre-filled email and "
                    + "send it; the employee is notified and receives the file. For a letter built from a template, "
                    + "open it again from the request (for example Open Employment Verification) and use its own send "
                    + "button (for example Send Employment Verification).")
                    + " An offer letter's email also carries the Direct Deposit Authorization, I-9 and W-4 forms, and "
                    + "the employee signs the letter in Waypoint; a letter that needs a signature is completed when the "
                    + "employee returns it signed.";
            case I983 -> {
                String submit = (employee ? "Open Document Requests, choose Request a document" : hrForMyself)
                        + ", then Immigration & Visa "
                        + "Support and Signed I-983. Upload the completed I-983 as a PDF (up to 10 MB, not "
                        + "password-protected) and, optionally, place your profile signature with Sign Document, then "
                        + "send it. It goes straight to review by your reporting manager (or a Company Admin). If it is "
                        + "returned for correction, open the request, read the reason and choose Resubmit, with a "
                        + "corrected file or signature if needed; a rejection is final. You can download your own "
                        + "versions, and the organization-signed copy appears once it is approved.";
                String review = "To review an I-983 " + (admin ? "(any in the organization)" : "assigned to you")
                        + ", open the request in Request Documents: preview or download the original and, if needed, "
                        + "Upload/Replace the file. Choose Sign Document to place the organization's authorized "
                        + "signature and Apply Signature (the Authorized Signature must be active in Organization "
                        + "Settings). Then Approve - the employee is notified and emailed the signed PDF - or choose "
                        + "Return for correction or Reject, each with a reason.";
                yield employee ? submit + " HR or a Company Admin reviews, signs and approves it."
                        : hr ? submit + " " + review
                        : "Company Admin accounts don't submit I-983 forms. " + review;
            }
            case EMPLOYEE_ACCOUNT -> employee
                    ? "Employee Management is available to HR and Company Admin accounts. Your reporting manager is shown "
                    + "in your profile; ask HR or your Company Admin if it needs to change. Only a Company Admin can edit "
                    + "the Profile Summary on your record; to change your own phone number, address or personal email, "
                    + "submit a profile change request."
                    : "Open Employee Management (" + (admin ? "the organization's HR users and employees"
                    : "your direct reports") + ") and select a person for their details. Change Reporting Manager: "
                    + "choose the new manager" + (admin ? " (an employee or HR user can report to an HR user or a "
                    + "Company Admin, without creating a reporting cycle)" : "") + ", an Effective Date (not before the "
                    + "earliest valid date) and an optional reason, then Confirm Change. Deactivate Account or Activate "
                    + "Account changes whether they can sign in; you can't change your own status"
                    + (admin ? ", and deactivating an HR user who has direct reports requires choosing who those reports "
                    + "move to in Reassign Employees To (the Deactivate button stays disabled until you do; the reports "
                    + "are reassigned with the deactivation). To upgrade an active employee account to HR, open their "
                    + "details, choose Change Role and then Promote to HR; their account, login ID and records carry over, "
                    + "and if they have no active HR user or Company Admin as reporting manager, the dialog asks you to "
                    + "Assign Reporting Manager first" : "")
                    + ". Export PDF or Export Excel exports the selected people, or everyone matching the "
                    + "filters." + (admin ? " " + PROFILE_SUMMARY_EDIT : " You can manage only your own direct reports, "
                    + "so for anyone else, including who they report to, ask a Company Admin. Only a Company Admin can "
                    + "edit someone's Profile Summary.");
            case DELEGATED_ACCESS -> admin
                    ? "Open Employee Management, select an HR or Employee account, and use the Organization access card "
                    + "to grant or revoke additional permissions separately from their primary role: View employee "
                    + "directory, View released employee documents, Use document download action, View submitted "
                    + "timesheets, Approve and reject submitted timesheets, View payroll readiness, and Send payroll "
                    + "readiness reminders. Each permission can be scoped to "
                    + "Assigned employees, Selected employees, or Entire organization; choose Save access - saving updates access immediately "
                    + "and is recorded in Audit History. " + ACCESS_SCOPES
                    : "Only a Company Admin can grant or change delegated access (in Employee Management under "
                    + "Organization access). If a Company Admin has granted you delegated permissions, open Delegated "
                    + "Access to use the tabs available to you: Employee directory, Employee documents (preview, or "
                    + "download when Use document download action is granted), and Timesheets (view, or approve and reject "
                    + "when Approve and reject submitted timesheets is granted). With View payroll readiness or Send "
                    + "payroll readiness reminders, Payroll Readiness appears in your menu for the people your access "
                    + "covers. " + ACCESS_SCOPES;
            case MY_SIGNATURE -> "Open your profile (" + (employee ? "My Profile" : "Profile in your profile menu") + "). "
                    + "In the signature section draw or type your name, or upload a PNG or JPG up to 2 MB, adjust it and "
                    + "choose Use Signature; Choose Different Signature replaces it and Remove Signature deletes it. "
                    + "Waypoint stamps this signature onto documents you sign."
                    + (admin ? " The organization's Authorized Signature uses the signatory Company Admin's own profile "
                    + "signature, so add yours before you save yourself as signatory in Organization Settings." : "");
            case ACCOUNT_EMAIL -> admin
                    ? "Open Profile in your profile menu and choose Change account email. Enter the New account email "
                    + "and your Current password, choose Send verification code, enter the 6-digit code sent to the new "
                    + "address and choose Confirm email. Use the new email the next time you sign in."
                    : "Only a Company Admin can change their sign-in email in Waypoint. To change the personal email on "
                    + "your profile, submit a profile change request for Personal Email.";
            case NOTIFICATIONS -> "Select the bell at the top of Waypoint to see your latest notifications and the unread "
                    + "count. Selecting a notification marks it as read and opens the page it is about; Mark all read "
                    + "marks them all as read. Workflow events (requests, approvals, rejections, reminders) create these "
                    + "notifications, and most are also emailed when email is set up.";
        };
    }

    /** The statuses the Document Requests status filter offers. */
    private static final String DOCUMENT_STATUSES =
            "Pending, Overdue, Submitted, Returned for Correction, Approved, Completed or Rejected";
}
