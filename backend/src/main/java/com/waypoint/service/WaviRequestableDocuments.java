package com.waypoint.service;

import java.util.List;
import java.util.Locale;

/**
 * The Request Documents form's own document types, in its order: what happens after a request (from the form's own
 * instructions) and other names people use for each. Mirrors SELF_SERVICE_DOCUMENT_TYPES and SELF_SERVICE_TYPE_CONFIG
 * in frontend/src/pages/myhr/features/documentRequests/selfServiceDocumentCatalog.js;
 * WaviRequestableDocumentsCatalogTest fails if the two drift apart. Types without a backend enum value (Salary
 * Verification, LCA, PERM, I-140) are submitted as OTHER with their exact title, exactly as the form does.
 */
final class WaviRequestableDocuments {

    private WaviRequestableDocuments() {
    }

    record DocumentType(String id, String label, String afterRequest, List<String> aliases) { }

    private static final String HR_PREPARES = "HR prepares and sends it; no signature is needed from you.";
    private static final String UPLOADED_TO_REQUEST = "Your HR or company admin uploads the document to your request; no "
            + "signature is needed from you.";

    static final List<DocumentType> TYPES = List.of(
            new DocumentType("OFFER_LETTER", "Offer Letter", "You attach six onboarding documents (Resume, Work Authorization "
                    + "Copy, Passport Copy (Complete Pages), I-94, Driver's License or State ID Copy, SSN Copy); the letter "
                    + "needs your signature and a signed return.", List.of("offer letter", "offer")),
            new DocumentType("EMPLOYMENT_VERIFICATION", "Employment Verification", HR_PREPARES,
                    List.of("employment verification", "verification letter", "employment letter", "proof of employment")),
            new DocumentType("EXPERIENCE_LETTER", "Experience and Relieving Letter", HR_PREPARES,
                    List.of("experience letter", "relieving letter", "experience", "relieving")),
            new DocumentType("SALARY_VERIFICATION", "Salary Verification Letter", HR_PREPARES,
                    List.of("salary verification", "salary letter", "salary certificate", "income verification")),
            new DocumentType("LCA", "LCA", UPLOADED_TO_REQUEST,
                    List.of("lca", "labor condition application", "labour condition application")),
            new DocumentType("PERM", "PERM", UPLOADED_TO_REQUEST, List.of("perm", "labor certification", "labour certification")),
            new DocumentType("I140", "I-140", UPLOADED_TO_REQUEST, List.of("i-140", "i140", "i 140")),
            new DocumentType("I983", "Signed I-983", "You upload your completed Form I-983 as a PDF; HR or a Company Admin "
                    + "reviews it and applies the organization's authorized signature.", List.of("i-983", "i983", "i 983")),
            new DocumentType("OTHER", "Other Employment Document", "You describe the document you need; HR decides whether a "
                    + "signature is required.", List.of("other employment document", "other document")));

    /** The form's type a message names, by label or a common name (the longest match wins); null when none. */
    static DocumentType named(String message) {
        if (message == null) return null;
        String text = " " + message.toLowerCase(Locale.ROOT).replace('’', '\'').replaceAll("[^a-z0-9 -]", " ")
                .replaceAll("\\s+", " ").strip() + " ";
        DocumentType best = null;
        int bestLength = 0;
        for (DocumentType type : TYPES) {
            List<String> names = new java.util.ArrayList<>(type.aliases());
            names.add(type.label().toLowerCase(Locale.ROOT));
            for (String alias : names) {
                if (text.contains(" " + alias + " ") && alias.length() > bestLength) {
                    best = type;
                    bestLength = alias.length();
                }
            }
        }
        return best;
    }

    private static final java.util.Set<String> ASKS_AVAILABILITY = java.util.Set.of("can", "could", "available", "types",
            "type", "kinds", "kind", "options", "requestable", "eligible", "allowed", "possible", "offer", "offered");
    private static final java.util.Set<String> ABOUT_OWN_REQUESTS = java.util.Set.of("status", "pending", "approved",
            "rejected", "submitted", "fulfilled", "progress", "my", "assigned", "waiting", "review", "approval", "approve",
            "queue");

    /**
     * Whether a message asks which document types can be requested, or whether one named type can be: a type of the
     * form named with an availability word ("can I request an LCA?"), or document-and-request words with one ("which
     * document types are available?"). The status of the user's own requests ("is my document request approved?")
     * is not such a question.
     */
    static boolean typesQuestion(String message) {
        if (message == null) return false;
        String normalized = WaviSpelling.correct(message.toLowerCase(Locale.ROOT));
        // How-to steps ("how do I request ...") and policy questions ("the offer letter policy for contractors") keep
        // their own answers: this is only "which types exist" and "can I request this one".
        List<String> tokens = List.of(normalized.split("[^a-z0-9]+"));
        if (tokens.stream().anyMatch(java.util.Set.of("policy", "policies", "rule", "rules")::contains)) return false;
        boolean availability = tokens.stream().anyMatch(ASKS_AVAILABILITY::contains);
        boolean request = tokens.stream().anyMatch(token -> token.startsWith("request") || token.equals("ask") || token.equals("get"));
        // "my" only blocks when it owns a request ("my document requests"), not "can I request my relieving letter".
        boolean ownRequests = tokens.stream().anyMatch(token -> !token.equals("my") && ABOUT_OWN_REQUESTS.contains(token))
                || String.join(" ", tokens).contains("my document request") || String.join(" ", tokens).contains("my requests");
        if (ownRequests) return false;
        // A named type: "can I / may I / am I allowed to request it?", a possibility asked by the user about requesting.
        boolean asker = tokens.contains("i") || tokens.contains("we") || tokens.contains("me");
        boolean possibility = tokens.contains("can") || tokens.contains("could") || tokens.contains("may")
                || tokens.contains("allowed") || tokens.contains("eligible") || tokens.contains("possible");
        // "Can I request it?" asks availability; "how do I request it?" (no possibility word) stays a how-to.
        // A question that starts with "how" asks for the steps ("how can I get a salary certificate?").
        if (normalized.strip().startsWith("how")) return false;
        if (named(message) != null) return asker && possibility && request;
        if ((WaviContinuation.isHowTo(normalized) && !possibility) || MyHrKnowledgeGrounding.isPolicyQuestion(message)) return false;
        boolean documents = tokens.stream().anyMatch(token -> token.startsWith("document") || token.equals("docs")
                || token.equals("doc") || token.equals("letter") || token.equals("certificate") || token.equals("form"));
        // Plain "what/which/list" never makes a type-list question on its own ("what about document requests?").
        boolean listing = tokens.stream().anyMatch(java.util.Set.of("types", "type", "kinds", "kind", "available", "options",
                "requestable")::contains);
        return documents && request && (listing || (asker && possibility));
    }

    static String labels() {
        return String.join(", ", TYPES.stream().map(DocumentType::label).toList());
    }
}
