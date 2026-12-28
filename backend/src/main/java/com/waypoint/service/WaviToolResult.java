package com.waypoint.service;

import java.util.List;

/**
 * What a tool, or the gate on its behalf, answered. The text is already rendered by deterministic Java code; a
 * record value never passes through a model to become a reply.
 *
 * @param pageKeys the page buttons to show (MyHrConversationIntents.Page names); null means "no opinion", as on
 *                 the existing routes that send none, and an empty list means "no buttons"
 * @param reasonCode a short code for logs and tests, never shown to the user
 * @param policyQuery for {@link Kind#POLICY_HANDOFF} only: the question to give the grounded policy pipeline
 */
record WaviToolResult(Kind kind, String text, List<String> pageKeys, String reasonCode, String policyQuery,
                      List<Long> facts, Evidence evidence) {

    /**
     * Retrieval metadata supplied by the service, never inferred from rendered language, and the listed records as
     * typed rows: exactly the rows shown on this page of the result.
     */
    record Evidence(Completeness completeness, Integer matchingRecords, List<Row> rows, String shareableSummary) {
        Evidence {
            if (completeness == null || (matchingRecords != null && matchingRecords < 0))
                throw new IllegalArgumentException("Invalid evidence metadata");
            rows = rows == null ? List.of() : List.copyOf(rows);
            shareableSummary = shareableSummary == null || shareableSummary.isBlank() ? null : shareableSummary.strip();
        }

        Evidence(Completeness completeness, Integer matchingRecords, List<Row> rows) {
            this(completeness, matchingRecords, rows, null);
        }

        /**
         * The same evidence with an aggregate summary (totals and labels only, no person's record) that may reach the
         * model even when the result itself stays inside Waypoint.
         */
        Evidence withShareableSummary(String summary) {
            return new Evidence(completeness, matchingRecords, rows, summary);
        }

        Evidence(Completeness completeness, Integer matchingRecords) {
            this(completeness, matchingRecords, List.of());
        }
    }

    /**
     * One listed record, or one per-person calculated measure, as authorized typed fields: whose it is ("you", or a
     * person reference carrying the record's account id ({@link WaviDataMinimizer#person}), which the agent resolves to
     * a handle within the user's current scope; null when the record is not about one person), its status, the period it
     * covers, the figures and dates it states, and what the user may do on it now ({@link #actions}). Free text and
     * private values are not part of it: they are never facts an answer may assert.
     *
     * @param module   the Waypoint module the record belongs to ({@link Module}); set where the module's own service rule
     *                 decided {@link #actions}, so an empty action set then means "nothing for the user to do", not
     *                 "unknown". Null for rows whose actions are not decided (people, payroll, reports).
     * @param category the record's kind within its module as the application names it (a document type, a profile
     *                 field); null when the module has none
     */
    record Row(String subject, String status, java.time.LocalDate from, java.time.LocalDate to,
               java.util.Map<String, java.math.BigDecimal> figures, java.util.Map<String, java.time.LocalDate> dates,
               java.util.Set<String> actions, Module module, String category) {
        Row {
            figures = figures == null ? java.util.Map.of()
                    : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(figures));
            dates = dates == null ? java.util.Map.of()
                    : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(dates));
            actions = actions == null ? java.util.Set.of() : java.util.Set.copyOf(actions);
            category = category == null || category.isBlank() ? null : category;
        }

        Row(String subject, String status, java.time.LocalDate from, java.time.LocalDate to,
            java.util.Map<String, java.math.BigDecimal> figures, java.util.Map<String, java.time.LocalDate> dates,
            java.util.Set<String> actions) {
            this(subject, status, from, to, figures, dates, actions, null, null);
        }

        Row(String subject, String status, java.time.LocalDate from, java.time.LocalDate to,
            java.util.Map<String, java.math.BigDecimal> figures, java.util.Map<String, java.time.LocalDate> dates) {
            this(subject, status, from, to, figures, dates, java.util.Set.of());
        }

        Row withSubject(String shownSubject) {
            return new Row(shownSubject, status, from, to, figures, dates, actions, module, category);
        }

        /**
         * The record with what the signed-in user may do on it now, as the service rules decide it (review, approve, a
         * document workflow step): an action is the user's own fact about this record, never something to infer.
         */
        Row withActions(java.util.Set<String> permitted) {
            return new Row(subject, status, from, to, figures, dates, permitted, module, category);
        }

        /** The record's module and category, with its actions as that module's service rule decided them. */
        Row asRecord(Module recordModule, String recordCategory, java.util.Set<String> permitted) {
            return new Row(subject, status, from, to, figures, dates, permitted, recordModule, recordCategory);
        }

        /**
         * The figures this record states for single days ("hours 2026-11-03"): a day's own entry, as distinct from the
         * record's totals over its whole period.
         */
        java.util.Map<java.time.LocalDate, java.util.Set<java.math.BigDecimal>> dayFigures() {
            java.util.Map<java.time.LocalDate, java.util.Set<java.math.BigDecimal>> days = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<String, java.math.BigDecimal> figure : figures.entrySet()) {
                String key = figure.getKey();
                int space = key == null ? -1 : key.lastIndexOf(' ');
                if (space < 0 || figure.getValue() == null) continue;
                try {
                    java.time.LocalDate day = java.time.LocalDate.parse(key.substring(space + 1));
                    days.computeIfAbsent(day, ignored -> new java.util.LinkedHashSet<>()).add(figure.getValue());
                } catch (java.time.format.DateTimeParseException notADay) {
                    // a whole-record figure
                }
            }
            return days;
        }

        @Override
        public String toString() {
            // Never the subject or values: they may identify a person.
            return "Row[" + module + ", " + status + ", " + figures.size() + " figures, " + dates.size() + " dates, actions "
                    + actions + "]";
        }
    }

    /** The Waypoint modules whose records carry service-decided actions. */
    enum Module { TIMESHEET, PROFILE_CHANGE, DOCUMENT_REQUEST }

    enum Completeness { COMPLETE, EMPTY, PARTIAL, INCOMPLETE }

    enum Kind {
        /** The tool answered from the actor's own records or fixed Waypoint facts. */
        ANSWER,
        /** The tool ran (or the role is outside it) and says honestly what it cannot answer. */
        NOT_AVAILABLE,
        /** The gate refused the decision; no tool ran. */
        REJECTED,
        /** The gate asked the user which of a few things they mean; no tool ran. */
        CLARIFY,
        /** A company-policy question for the existing grounded pipeline; nothing was answered here. */
        POLICY_HANDOFF,
        /** A general HR or writing question for the existing general provider path; nothing was answered here. */
        GENERAL_HANDOFF
    }

    WaviToolResult {
        pageKeys = pageKeys == null ? null : List.copyOf(pageKeys);
        facts = facts == null ? List.of() : List.copyOf(facts);
    }

    /** A result with no typed facts: the text is the evidence. */
    WaviToolResult(Kind kind, String text, List<String> pageKeys, String reasonCode, String policyQuery) {
        this(kind, text, pageKeys, reasonCode, policyQuery, List.of(), null);
    }

    WaviToolResult(Kind kind, String text, List<String> pageKeys, String reasonCode, String policyQuery,
                   List<Long> facts) {
        this(kind, text, pageKeys, reasonCode, policyQuery, facts, null);
    }

    /**
     * An answer that also states numbers the SERVER calculated (a total over several counts). They are typed facts: the
     * answer may quote them, and the model is never asked to add anything up.
     */
    static WaviToolResult answer(String text, List<String> pageKeys, List<Long> facts) {
        return new WaviToolResult(Kind.ANSWER, text, pageKeys, "ANSWERED", null, facts);
    }

    static WaviToolResult answer(String text, List<String> pageKeys) {
        return new WaviToolResult(Kind.ANSWER, text, pageKeys, "ANSWERED", null);
    }

    static WaviToolResult notAvailable(String reasonCode, String text, List<String> pageKeys) {
        return new WaviToolResult(Kind.NOT_AVAILABLE, text, pageKeys, reasonCode, null);
    }

    static WaviToolResult rejected(String reasonCode, String text) {
        return new WaviToolResult(Kind.REJECTED, text, List.of(), reasonCode, null);
    }

    /** No page opinion (null), like the existing clarification route. */
    static WaviToolResult clarify(String text) {
        return new WaviToolResult(Kind.CLARIFY, text, null, "CLARIFY", null);
    }

    static WaviToolResult generalHandoff() {
        return new WaviToolResult(Kind.GENERAL_HANDOFF, null, null, "GENERAL_HANDOFF", null);
    }

    static WaviToolResult policyHandoff(String query) {
        return new WaviToolResult(Kind.POLICY_HANDOFF, null, null, "POLICY_HANDOFF", query);
    }

    @Override
    public String toString() {
        // Never the reply text or query: they may hold personal records.
        return "WaviToolResult[" + kind + ", " + reasonCode + "]";
    }
}
