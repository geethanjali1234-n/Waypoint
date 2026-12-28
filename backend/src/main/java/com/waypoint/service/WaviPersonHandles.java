package com.waypoint.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Temporary, opaque person references for the model: {@code [P1]}, {@code [P2]}. The model reasons over authorized
 * records and writes answers with handles; the server swaps real names back in only after it has checked the answer.
 *
 * <ul>
 *   <li><b>Nothing identifying is model-visible.</b> Names in tool results, in the user's message and in replayed
 *       history are replaced by handles before anything leaves the process. A handle means nothing outside its table.</li>
 *   <li><b>A handle lives in one table, bound to one actor and one login session</b> ({@link Registry}). A handle from
 *       another session, another user, or one the server never issued does not resolve; the answer is then rejected.</li>
 *   <li><b>Substitution re-checks scope.</b> A handle for a person who is in the actor's authorized scope RIGHT NOW is
 *       replaced by that person's current name from the current scope list; a person no longer in scope does not resolve.
 *       A user can type "[P3]"; it resolves only to someone in their own scope and session, which they could already see.</li>
 *   <li><b>This is pseudonymization, not anonymization.</b> The server can re-identify, so records behind a handle remain
 *       personal data and stay under the organization's record approval. Handles are not a substitute for that approval;
 *       they stop the NAMES themselves (and anything derived from them, such as e-mail or ID) from leaving.</li>
 * </ul>
 *
 * The name list comes from records the actor may already see (their own profile, their manager, their review scope);
 * replacement is by exact name, never by guessing at wording.
 */
final class WaviPersonHandles {

    /**
     * A person the actor may already see. {@code userId} is null for a name seen only as text (e.g. a manager's name).
     * {@code employeeId} is populated ONLY when the actor is currently authorized to see that person's employee ID
     * (self, reviewer team scope, or delegated directory view) so ID-based questions resolve to opaque handles
     * locally without ever exposing the identifier externally.
     */
    record Person(String userId, String name, String employeeId, String loginId) {
        Person(String userId, String name) {
            this(userId, name, null, null);
        }

        Person(String userId, String name, String employeeId) {
            this(userId, name, employeeId, null);
        }

        String key() {
            return userId != null && !userId.isBlank() ? userId : "name:" + normalize(name);
        }
    }

    private static final Pattern HANDLE = Pattern.compile("\\[P(\\d{1,4})\\]");

    /** One actor's handles in one session. Server memory only; never sent anywhere. */
    static final class Table {
        private final Map<String, String> keyToHandle = new LinkedHashMap<>();
        private final Map<String, String> handleToKey = new HashMap<>();
        private final Map<String, String> keyToName = new HashMap<>();
        private int next = 1;

        private long touchedMillis;

        synchronized String handleFor(Person person) {
            String key = person.key();
            String handle = keyToHandle.get(key);
            if (handle == null) {
                handle = "P" + next++;
                keyToHandle.put(key, handle);
                handleToKey.put(handle, key);
            }
            keyToName.put(key, person.name());
            return handle;
        }

        synchronized String keyFor(String handle) {
            return handleToKey.get(handle);
        }

        synchronized String lastKnownName(String key) {
            return keyToName.get(key);
        }

        /** Names this table has already turned into handles, so history that mentions a person who has since left the
         *  actor's scope is still hidden. */
        synchronized Map<String, String> knownNamesByKey() {
            return new HashMap<>(keyToName);
        }

        /**
         * Value references ([[V1]]) for this conversation: one reference means one record value of one subject and
         * field for the whole conversation (see {@link #valuePlaceholder}). Only the reference is ever sent; the value
         * is filled in from the CURRENT turn's own record reads (see WaviAgentLoop), never from this map, so a stored
         * reference can never put a value the user may no longer see, or a value that has since changed, into an answer.
         */
        private final Map<String, String> valueReferences = new LinkedHashMap<>(64, 0.75f, true);
        private int nextValue = 1;
        static final int MAX_VALUE_REFERENCES = 2_000;
        /** Placeholders are written with at most four digits; past that the conversation's references start over. */
        static final int MAX_VALUE_NUMBER = 9_999;

        /**
         * The reference for one value of one subject and field: the same (subject, field, value) always gets the same
         * reference in this conversation, a different person's or field's value never does, and a changed value gets a
         * new reference (the old one then has nothing to fill in).
         */
        synchronized String valuePlaceholder(String context, String value) {
            String key = (context == null ? "" : context) + '\u0000' + value;
            String placeholder = valueReferences.get(key);
            if (placeholder != null) return placeholder;
            if (nextValue > MAX_VALUE_NUMBER) {
                // Start over; replayed answers that used the old references go too, so none can be misread.
                valueReferences.clear();
                replay.clear();
                nextValue = 1;
            }
            placeholder = "[[V" + nextValue++ + "]]";
            valueReferences.put(key, placeholder);
            while (valueReferences.size() > MAX_VALUE_REFERENCES) {
                valueReferences.remove(valueReferences.keySet().iterator().next());
            }
            return placeholder;
        }

        /**
         * What the model itself saw and wrote in an earlier turn, keyed by the answer the user was shown: the question
         * as it was sent (minimized, names as handles) and the model's own answer (handles and value references, never
         * the filled-in values). Replaying THIS, instead of the visible answer, keeps references and people the same
         * across turns and never sends a value Waypoint filled in. Server memory only: after a restart or expiry the
         * visible answer is NOT replayed (see WaviAgentLoop#initialMessages).
         */
        private final Map<String, Exchange> replay = new LinkedHashMap<>();
        static final int MAX_REPLAYED = 20;
        private int nextRead = 1;

        /** Result references (R1, R2, ...) run on across the conversation, so an old answer's never names a new read. */
        synchronized int nextReadNumber() {
            if (nextRead > 99_999) nextRead = 1;
            return nextRead++;
        }

        record Exchange(String question, String answer, Set<String> peopleScope, String readContext) {
        }

        synchronized void rememberExchange(String userQuestion, String shownAnswer, String question, String modelAnswer,
                                           Set<String> peopleScope) {
            rememberExchange(userQuestion, shownAnswer, question, modelAnswer, peopleScope, "");
        }

        synchronized void rememberExchange(String userQuestion, String shownAnswer, String question, String modelAnswer,
                                           Set<String> peopleScope, String readContext) {
            String key = replayKey(userQuestion, shownAnswer);
            if (key == null || question == null || modelAnswer == null || peopleScope == null) return;
            replay.remove(key);
            replay.put(key, new Exchange(question, modelAnswer, Set.copyOf(peopleScope), readContext));
            while (replay.size() > MAX_REPLAYED) replay.remove(replay.keySet().iterator().next());
        }

        synchronized Exchange exchangeFor(String userQuestion, String shownAnswer, Set<String> peopleScope) {
            String key = replayKey(userQuestion, shownAnswer);
            Exchange exchange = key == null ? null : replay.get(key);
            return exchange != null && exchange.peopleScope().equals(peopleScope) ? exchange : null;
        }

        /** Bounded, opaque snapshot (userId->handle and minimized model-safe exchanges; zero real names or PII values). */
        synchronized WaviDialogueStore.ReplaySnapshot snapshotReplay() {
            if (replay.isEmpty() && keyToHandle.isEmpty()) return null;
            Map<String, String> opaqueHandles = new LinkedHashMap<>();
            keyToHandle.forEach((key, handle) -> {
                if (key != null && !key.startsWith("name:") && handle != null) opaqueHandles.put(key, handle);
            });
            List<WaviDialogueStore.ReplayExchange> recent = new ArrayList<>();
            int skip = Math.max(0, replay.size() - 5);
            int seen = 0;
            for (Map.Entry<String, Exchange> entry : replay.entrySet()) {
                if (seen++ < skip) continue;
                Exchange ex = entry.getValue();
                recent.add(new WaviDialogueStore.ReplayExchange(entry.getKey(), ex.question(), ex.answer(),
                        ex.peopleScope(), ex.readContext()));
            }
            return new WaviDialogueStore.ReplaySnapshot(opaqueHandles, next, nextRead, recent);
        }

        /** Restores persisted opaque handles and minimized exchanges after a restart or on another instance. */
        synchronized void restoreReplay(WaviDialogueStore.ReplaySnapshot snapshot) {
            if (snapshot == null) return;
            snapshot.keyToHandle().forEach((key, handle) -> {
                if (key == null || key.startsWith("name:") || handle == null) return;
                if (!keyToHandle.containsKey(key) && !handleToKey.containsKey(handle)) {
                    keyToHandle.put(key, handle);
                    handleToKey.put(handle, key);
                }
            });
            if (snapshot.nextHandle() > next) next = snapshot.nextHandle();
            if (snapshot.nextRead() > nextRead) nextRead = snapshot.nextRead();
            for (WaviDialogueStore.ReplayExchange ex : snapshot.exchanges()) {
                if (ex.key() == null || ex.question() == null || ex.answer() == null || replay.containsKey(ex.key())) continue;
                replay.put(ex.key(), new Exchange(ex.question(), ex.answer(), ex.peopleScope(), ex.readContext()));
            }
            while (replay.size() > MAX_REPLAYED) replay.remove(replay.keySet().iterator().next());
        }

        static Set<String> scopeKeys(List<Person> people, com.waypoint.enums.UserRole role) {
            if (people == null || role == null) return null;
            Set<String> keys = new HashSet<>();
            keys.add("role:" + role.name());
            for (Person person : people) if (person != null) keys.add("person:" + person.key());
            return Set.copyOf(keys);
        }

        static Set<String> scopeKeys(List<Person> people, com.waypoint.enums.UserRole role, String organizationId) {
            return scopeKeys(people, role, organizationId, Set.of());
        }

        static Set<String> scopeKeys(List<Person> people, com.waypoint.enums.UserRole role, String organizationId,
                                     Set<String> authorizationKeys) {
            Set<String> base = scopeKeys(people, role);
            if (base == null || organizationId == null || organizationId.isBlank()) return null;
            Set<String> keys = new HashSet<>(base);
            keys.add("organization:" + organizationId);
            if (authorizationKeys != null) {
                for (String key : authorizationKeys) {
                    if (key != null && !key.isBlank()) keys.add(key);
                }
            }
            return Set.copyOf(keys);
        }

        /**
         * The turn as the browser returns it: whitespace collapsed and only the start of each part, because a very long
         * reply is shortened before it is stamped (MyHrChatService.withinHistoryLimit). Hashed, so no text is kept here.
         */
        static String replayKey(String userQuestion, String shownAnswer) {
            if (userQuestion == null || userQuestion.isBlank() || shownAnswer == null || shownAnswer.isBlank()) return null;
            // The question as typed and the answer as shown: two turns that got the same answer ("You have no
            // timesheets waiting.") never stand for each other.
            String normalized = start(userQuestion) + "\u0000" + start(shownAnswer);
            try {
                byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(normalized.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return java.util.HexFormat.of().formatHex(digest);
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        private static String start(String text) {
            String normalized = text.strip().replaceAll("\\s+", " ");
            return normalized.length() > 1_000 ? normalized.substring(0, 1_000) : normalized;
        }

        synchronized void touch(long nowMillis) {
            touchedMillis = nowMillis;
        }

        synchronized long touched() {
            return touchedMillis;
        }
    }

    /** Tables by actor and session; bounded and expiring. */
    static final class Registry {
        private final long ttlMillis;
        private final int maxTables;
        private final Map<String, Table> tables = new LinkedHashMap<>(64, 0.75f, true);

        Registry(java.time.Duration ttl, int maxTables) {
            this.ttlMillis = ttl.toMillis();
            this.maxTables = maxTables;
        }

        Table table(String actorKey, String sessionKey, long nowMillis) {
            String key = actorKey + "|" + sessionKey;
            synchronized (tables) {
                tables.values().removeIf(table -> nowMillis - table.touched() > ttlMillis);
                Table table = tables.computeIfAbsent(key, ignored -> new Table());
                table.touch(nowMillis);
                while (tables.size() > maxTables) {
                    String eldest = tables.keySet().iterator().next();
                    tables.remove(eldest);
                }
                return table;
            }
        }
    }

    private final Table table;
    /** Everyone to hide: the current scope plus names this session has already hidden. Longest names first. */
    private final List<Candidate> candidates;
    /** Unambiguous employee IDs in the actor's CURRENT authorized scope only; longest first. */
    private final List<Candidate> employeeIdCandidates;
    private final Set<String> ambiguousNames;

    private record Candidate(Person person, Pattern pattern) {
    }

    /** What an organization member outside the actor's scope becomes: generic, never a handle, never resolvable. */
    static final String OUTSIDER = "[another person]";
    /** Names of organization members outside the actor's scope (server memory only); longest first. */
    private final List<Pattern> outsiders;

    WaviPersonHandles(Table table, List<Person> visible) {
        this(table, visible, List.of());
    }

    /**
     * @param organizationNames every member name of the actor's own organization, read locally; names already in the
     *                          actor's scope keep their handles, the rest become {@link #OUTSIDER}. Never sent anywhere.
     */
    WaviPersonHandles(Table table, List<Person> visible, List<String> organizationNames) {
        this.table = table;
        Map<String, Person> byKey = new LinkedHashMap<>();
        Map<String, List<Person>> byEmployeeId = new LinkedHashMap<>();
        for (Person person : visible == null ? List.<Person>of() : visible) {
            if (person == null || person.name() == null || person.name().isBlank()) continue;
            Person existing = byKey.get(person.key());
            if (existing == null || (existing.employeeId() == null && person.employeeId() != null)) {
                byKey.put(person.key(), person);
            }
            for (String id : new String[]{person.employeeId(), person.loginId()}) {
                if (id != null && id.strip().length() >= 3) {
                    byEmployeeId.computeIfAbsent(id.strip().toUpperCase(Locale.ROOT), ignored -> new ArrayList<>()).add(person);
                }
            }
        }
        table.knownNamesByKey().forEach((key, name) -> byKey.putIfAbsent(key,
                new Person(key.startsWith("name:") ? null : key, name)));
        // A name kept without an account (a reporting manager's name, as text shows it) is the person in scope who has that
        // name when exactly one does: one person has one handle, or their records look like two people's.
        Map<String, Set<String>> accountsByName = new HashMap<>();
        for (Person person : byKey.values()) {
            if (person.userId() != null && !person.userId().isBlank()) {
                accountsByName.computeIfAbsent(normalize(person.name()), ignored -> new HashSet<>()).add(person.key());
            }
        }
        byKey.values().removeIf(person -> (person.userId() == null || person.userId().isBlank())
                && accountsByName.getOrDefault(normalize(person.name()), Set.of()).size() == 1);
        List<Candidate> idList = new ArrayList<>();
        for (Map.Entry<String, List<Person>> entry : byEmployeeId.entrySet()) {
            Set<String> distinctKeys = new HashSet<>();
            for (Person person : entry.getValue()) distinctKeys.add(person.key());
            if (distinctKeys.size() == 1) {
                idList.add(new Candidate(entry.getValue().getFirst(), employeeIdPattern(entry.getKey())));
            }
        }
        idList.sort(Comparator.comparingInt((Candidate c) -> c.pattern().pattern().length()).reversed());
        this.employeeIdCandidates = List.copyOf(idList);
        List<Candidate> list = new ArrayList<>();
        for (Person person : byKey.values()) {
            list.add(new Candidate(person, namePattern(person.name())));
        }
        list.sort(Comparator.comparingInt((Candidate candidate) -> candidate.person().name().length()).reversed());
        this.candidates = List.copyOf(list);
        Map<String, Set<String>> nameKeys = new HashMap<>();
        for (Candidate candidate : list) {
            // A name-only alias is not evidence of another person: it can be the same person as an ID-backed entry.
            if (candidate.person().userId() == null || candidate.person().userId().isBlank()) continue;
            nameKeys.computeIfAbsent(normalize(candidate.person().name()), ignored -> new HashSet<>())
                    .add(candidate.person().key());
        }
        Set<String> ambiguous = new HashSet<>();
        nameKeys.forEach((name, keys) -> { if (keys.size() > 1) ambiguous.add(name); });
        this.ambiguousNames = Set.copyOf(ambiguous);
        java.util.Set<String> inScope = new java.util.HashSet<>();
        for (Candidate candidate : list) {
            inScope.add(normalize(candidate.person().name()));
            for (String part : candidate.person().name().strip().split("\s+")) inScope.add(normalize(part));
        }
        java.util.Set<String> outsiderParts = new java.util.HashSet<>();
        java.util.Set<String> outsiderTerms = new java.util.TreeSet<>(Comparator.comparingInt(String::length).reversed()
                .thenComparing(Comparator.naturalOrder()));
        java.util.Set<String> partTerms = new java.util.TreeSet<>(Comparator.comparingInt(String::length).reversed()
                .thenComparing(Comparator.naturalOrder()));
        for (String name : organizationNames == null ? List.<String>of() : organizationNames) {
            if (name == null || name.isBlank() || inScope.contains(normalize(name))) continue;
            outsiderTerms.add(name.strip().replaceAll("\s+", " "));
            // A single name part also identifies them, unless it is shared with someone the actor may already see.
            for (String part : name.strip().split("\s+")) {
                if (part.length() >= 3 && !inScope.contains(normalize(part))) partTerms.add(part);
                outsiderParts.add(part.toLowerCase(Locale.ROOT));
            }
        }
        List<Pattern> patterns = new ArrayList<>();
        // Full names in any case; a single name part only when capitalised, so ordinary words ("will", "rose") stay.
        for (String term : outsiderTerms) patterns.add(namePattern(term));
        for (String part : partTerms) {
            if (outsiderTerms.stream().anyMatch(term -> normalize(term).equals(normalize(part)))) continue;
            patterns.add(Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(capitalise(part.toLowerCase(Locale.ROOT)))
                    + "(?![\\p{L}\\p{N}])"));
        }
        this.outsiders = List.copyOf(patterns);
        this.outsiderParts = Set.copyOf(outsiderParts);
    }

    /** Name parts of organization members outside scope, lower case: a near-miss that could be theirs is left alone. */
    private final Set<String> outsiderParts;

    /** Organization members outside scope: replaced, case-insensitively and anywhere, by the generic reference. */
    private String hideOutsiders(String text) {
        String result = text;
        for (Pattern pattern : outsiders) result = pattern.matcher(result).replaceAll(Matcher.quoteReplacement(OUTSIDER));
        return result;
    }

    /** True if text still names an organization member outside the actor's scope (it should not, after hiding). */
    boolean containsOutsiderName(String text) {
        if (text == null) return false;
        for (Pattern pattern : outsiders) if (pattern.matcher(text).find()) return true;
        return false;
    }

    private static Pattern namePattern(String name) {
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(name.strip()) + "(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static Pattern employeeIdPattern(String employeeId) {
        return Pattern.compile("(?<![\\p{L}\\p{N}_-])" + Pattern.quote(employeeId.strip()) + "(?![\\p{L}\\p{N}_-])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /** Replaces unambiguous in-scope employee IDs in a user message with opaque handles before external minimization. */
    private String hideEmployeeIds(String message) {
        if (message == null || message.isEmpty() || employeeIdCandidates.isEmpty()) return message;
        record Hit(int start, int end, Candidate candidate) {}
        List<Hit> hits = new ArrayList<>();
        for (Candidate candidate : employeeIdCandidates) {
            Matcher matcher = candidate.pattern().matcher(message);
            while (matcher.find()) {
                int start = matcher.start(), end = matcher.end();
                boolean overlaps = hits.stream().anyMatch(h -> start < h.end() && end > h.start());
                if (!overlaps) hits.add(new Hit(start, end, candidate));
            }
        }
        if (hits.isEmpty()) return message;
        hits.sort(Comparator.comparingInt(Hit::start));
        StringBuilder out = new StringBuilder(message.length());
        int cursor = 0;
        for (Hit hit : hits) {
            out.append(message, cursor, hit.start());
            out.append('[').append(table.handleFor(hit.candidate().person())).append(']');
            cursor = hit.end();
        }
        return out.append(message, cursor, message.length()).toString();
    }

    /** True when at least one name is known, so hiding can actually hide something. */
    boolean active() {
        return !candidates.isEmpty() || !outsiders.isEmpty();
    }

    /** Full names (and only full names) become handles: tool results, history and the previous exchange. */
    String hide(String text) {
        if (text == null || text.isEmpty()) return "";
        // Longest names claim their text first (so "Ravi Teja" is not split by a shorter name); handles are then issued in
        // the order the people appear, which keeps [P1] the first person the reader meets.
        record Hit(int start, int end, Candidate candidate) {
        }
        List<Hit> hits = new ArrayList<>();
        for (Candidate candidate : candidates) {
            Matcher matcher = candidate.pattern().matcher(text);
            while (matcher.find()) {
                int start = matcher.start();
                int end = matcher.end();
                boolean overlaps = hits.stream().anyMatch(hit -> start < hit.end() && end > hit.start());
                if (!overlaps) hits.add(new Hit(start, end, candidate));
            }
        }
        if (hits.isEmpty()) return hideOutsiders(text);
        hits.sort(Comparator.comparingInt(Hit::start));
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        for (Hit hit : hits) {
            out.append(text, cursor, hit.start());
            if (ambiguousNames.contains(normalize(hit.candidate().person().name()))) {
                out.append("[person with an ambiguous name]");
            } else {
                out.append('[').append(table.handleFor(hit.candidate().person())).append(']');
            }
            cursor = hit.end();
        }
        return hideOutsiders(out.append(text, cursor, text.length()).toString());
    }

    /**
     * The user's own message: full names, then a single name part (first or last name) that belongs to exactly one
     * person and is written with a capital in the middle of the message. A word that is merely a name elsewhere
     * ("will", "rose") is not touched.
     */
    String hideMessage(String message) {
        String result = hide(hideEmployeeIds(message));
        Map<String, List<Candidate>> byToken = new HashMap<>();
        for (Candidate candidate : candidates) {
            for (String token : candidate.person().name().strip().split("\\s+")) {
                if (token.length() >= 3) byToken.computeIfAbsent(token.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>()).add(candidate);
            }
        }
        // A name part found in the message gets its handle in the order the people appear, not in map order.
        record TokenHit(int position, Pattern pattern, Candidate candidate) {
        }
        List<TokenHit> hits = new ArrayList<>();
        for (Map.Entry<String, List<Candidate>> entry : byToken.entrySet()) {
            if (entry.getValue().size() != 1) continue;
            Pattern capitalised = Pattern.compile("(?<=\\S\\s)(?<![\\p{L}\\p{N}])" + Pattern.quote(capitalise(entry.getKey()))
                    + "(?![\\p{L}\\p{N}])");
            Matcher matcher = capitalised.matcher(result);
            if (matcher.find()) hits.add(new TokenHit(matcher.start(), capitalised, entry.getValue().getFirst()));
        }
        hits.sort(Comparator.comparingInt(TokenHit::position));
        for (TokenHit hit : hits) {
            String handle = "[" + table.handleFor(hit.candidate().person()) + "]";
            result = hit.pattern().matcher(result).replaceAll(Matcher.quoteReplacement(handle));
        }
        return collapseRepeatedHandles(resolveLooseNameParts(result));
    }

    /** A word standing alone: never part of an e-mail address, domain, path or identifier ("asha.rao@example.test"). */
    private static final Pattern WORD = Pattern.compile("(?<![\\p{L}\\p{N}\\[@._/+-])\\p{L}[\\p{L}'’-]{2,}(?![\\p{L}\\p{N}\\]@_/+]|[.-][\\p{L}\\p{N}])");

    /**
     * Ordinary words that are also common name parts. Written in lower case they stay words; a capitalised one is still
     * resolved by the exact rule above. Generic English, not tied to any question.
     */
    static final Set<String> ORDINARY_WORDS = Set.of("will", "mark", "rose", "june", "july", "april", "may", "grace",
            "hope", "joy", "faith", "bill", "frank", "dawn", "summer", "hunter", "page", "price", "young", "king", "long",
            "black", "white", "brown", "green", "gray", "grey", "hill", "wood", "stone", "rich", "chase", "miles", "lane",
            "field", "bell", "cash", "ward", "reed", "love", "hall", "rice", "carter", "baker", "cook", "park", "case",
            "west", "north", "south", "east", "best", "sage", "jade", "ruby", "pearl", "amber", "crystal", "lily", "iris",
            "daisy", "violet", "holly", "ivy", "art", "ray", "gene", "jack", "don", "drew", "sean", "max",
            "first", "last", "name", "names", "what", "when", "where", "which", "with", "this", "that", "their", "them",
            "they", "have", "hours", "hour", "week", "weeks", "month", "report", "reports", "team", "employee",
            "employees", "manager", "managers", "admin", "status", "approved", "rejected", "submitted", "pending",
            "profile", "timesheet", "timesheets", "document", "documents", "request", "requests", "about", "show",
            "tell", "list", "many", "much", "more", "most", "less", "than", "from", "into", "over", "under", "after",
            "before", "since", "until", "also", "only", "each", "every", "some", "none", "both", "either", "please",
            "thanks", "could", "would", "should", "does", "did", "done", "work", "worked", "working", "total", "test",
            "tests", "testing");

    /**
     * The user's own words after the exact rules: a name part written in lower case, or a close misspelling of one, that
     * belongs to exactly one person in the actor's CURRENT scope. Never an ordinary word, never a word that could equally
     * be a name part of someone outside the scope or of a second person in it; anything uncertain stays as written.
     */
    private String resolveLooseNameParts(String message) {
        if (candidates.isEmpty() || message == null || message.isEmpty()) return message;
        Map<String, Set<String>> keysByPart = new HashMap<>();
        Map<String, Person> personByKey = new HashMap<>();
        for (Candidate candidate : candidates) {
            Person person = candidate.person();
            if (person.userId() == null || person.userId().isBlank()) continue;
            personByKey.put(person.key(), person);
            for (String part : person.name().strip().split("\\s+")) {
                String lower = part.toLowerCase(Locale.ROOT);
                if (lower.length() >= 3) keysByPart.computeIfAbsent(lower, ignored -> new HashSet<>()).add(person.key());
            }
        }
        Matcher matcher = WORD.matcher(message);
        StringBuilder out = new StringBuilder(message.length());
        int cursor = 0;
        while (matcher.find()) {
            String word = matcher.group();
            String lower = word.toLowerCase(Locale.ROOT);
            if (ORDINARY_WORDS.contains(lower)) continue;
            String key = looseMatch(lower, keysByPart);
            if (key == null) continue;
            out.append(message, cursor, matcher.start()).append('[').append(table.handleFor(personByKey.get(key))).append(']');
            cursor = matcher.end();
        }
        return cursor == 0 ? message : out.append(message, cursor, message.length()).toString();
    }

    /** The one person whose name part this word is (exactly, in any case) or nearly is; null when not exactly one. */
    private String looseMatch(String word, Map<String, Set<String>> keysByPart) {
        Set<String> exact = keysByPart.get(word);
        if (exact != null) return exact.size() == 1 && !outsiderParts.contains(word) ? exact.iterator().next() : null;
        if (word.length() < 5) return null;
        int allowed = word.length() >= 8 ? 2 : 1;
        for (String outsider : outsiderParts) {
            if (outsider.charAt(0) == word.charAt(0) && withinEdits(word, outsider, allowed)) return null;
        }
        Set<String> keys = new HashSet<>();
        for (Map.Entry<String, Set<String>> entry : keysByPart.entrySet()) {
            String part = entry.getKey();
            if (part.length() < 4 || part.charAt(0) != word.charAt(0) || !withinEdits(word, part, allowed)) continue;
            keys.addAll(entry.getValue());
        }
        return keys.size() == 1 ? keys.iterator().next() : null;
    }

    /** Optimal string alignment distance (insert, delete, substitute, swap neighbours) is at most {@code limit}. */
    static boolean withinEdits(String a, String b, int limit) {
        if (Math.abs(a.length() - b.length()) > limit) return false;
        int[][] d = new int[a.length() + 1][b.length() + 1];
        for (int i = 0; i <= a.length(); i++) d[i][0] = i;
        for (int j = 0; j <= b.length(); j++) d[0][j] = j;
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                d[i][j] = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + cost);
                if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
                    d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
                }
            }
        }
        return d[a.length()][b.length()] <= limit;
    }

    /** "[P1] [P1]" (a first and a last name both resolved to the same person) reads as one reference. */
    private static String collapseRepeatedHandles(String text) {
        return text == null ? null : text.replaceAll("\\[(P\\d{1,4})\\](?:\\s+\\[\\1\\])+", "[$1]");
    }

    private static String capitalise(String lower) {
        return lower.isEmpty() ? lower : Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }

    /**
     * The person a handle stands for, but ONLY if the handle was issued in this table and that person is in the actor's
     * CURRENT scope. A guessed, stale, foreign or out-of-scope handle gives null, and nothing about who it might have
     * been. This is how a handle becomes a validated tool argument: the caller then runs the tool for that person's name
     * inside the same scope-checked lookup a typed name would use.
     */
    Person resolve(String handle, List<Person> currentVisible) {
        if (handle == null || !handle.matches("P\\d{1,4}")) return null;
        String key = table.keyFor(handle);
        if (key == null) return null;
        for (Person person : currentVisible == null ? List.<Person>of() : currentVisible) {
            if (person != null && person.name() != null && key.equals(person.key())) return person;
        }
        return null;
    }

    /**
     * The people in the actor's CURRENT scope that the model's own words for a person can mean, for a tool argument the
     * model wrote as words ("ravi", "Teja", "Ravy T.") rather than a handle. Only {@code currentVisible} is searched, so
     * the result can never name someone outside the actor's scope or organization; the caller tells the model only
     * handles. One general rule for every name and wording: every word the model gave must match a part of the name
     * (exactly, as its beginning, or within a small spelling distance), or the words are the person's employee ID. A
     * person whose full name the words state exactly is preferred over partial matches. Empty: nobody in scope.
     */
    List<Person> matchReference(String words, List<Person> currentVisible) {
        if (words == null || currentVisible == null) return List.of();
        List<String> tokens = new ArrayList<>();
        for (Matcher token = REFERENCE_WORD.matcher(words.toLowerCase(Locale.ROOT)); token.find(); ) tokens.add(token.group());
        if (tokens.isEmpty()) return List.of();
        String compact = words.strip();
        List<Person> exact = new ArrayList<>();
        List<Person> partial = new ArrayList<>();
        // One entry per account: the scope list holds the same person once per source (own team, delegated grant,
        // directory). A name-only entry (a manager's name kept for masking, with no account) is never a match: a tool
        // can only run for an account, and a name alone must never become an unrestricted search.
        Set<String> seen = new HashSet<>();
        for (Person person : currentVisible) {
            if (person == null || person.name() == null || person.name().isBlank()) continue;
            if (person.userId() == null || person.userId().isBlank() || !seen.add(person.userId())) continue;
            if (person.employeeId() != null && person.employeeId().equalsIgnoreCase(compact)) return List.of(person);
            List<String> parts = new ArrayList<>();
            for (Matcher part = REFERENCE_WORD.matcher(person.name().toLowerCase(Locale.ROOT)); part.find(); ) parts.add(part.group());
            if (parts.equals(tokens)) {
                exact.add(person);
                continue;
            }
            boolean all = true;
            for (String token : tokens) {
                boolean matched = false;
                for (String part : parts) {
                    if (part.equals(token) || part.startsWith(token)
                            || (token.length() >= 4 && part.length() >= 4 && token.charAt(0) == part.charAt(0)
                                && withinEdits(token, part, token.length() >= 8 ? 2 : 1))) {
                        matched = true;
                        break;
                    }
                }
                if (!matched) {
                    all = false;
                    break;
                }
            }
            if (all) partial.add(person);
        }
        return exact.isEmpty() ? List.copyOf(partial) : List.copyOf(exact);
    }

    /** A run of letters (any script) of at least two; a single letter (a possessive "s", an initial) is not a word. */
    private static final Pattern REFERENCE_WORD = Pattern.compile("\\p{L}{2,}");

    /** Words that refer to the signed-in user rather than name anyone ("me", "my own", "the current user"). */
    private static final Set<String> USER_WORDS = Set.of("me", "my", "mine", "myself", "own", "you", "your", "yours",
            "yourself", "self", "user", "current", "signed", "logged", "the", "in");

    /**
     * True when the model's words for a person mean the signed-in user, not someone to search for: such words are
     * resolved to the authenticated account, never matched against the names in the user's scope ("me" is not the
     * beginning of "Meera").
     */
    static boolean refersToUser(String words) {
        if (words == null) return false;
        boolean any = false;
        for (Matcher token = REFERENCE_WORD.matcher(words.toLowerCase(Locale.ROOT)); token.find(); ) {
            if (!USER_WORDS.contains(token.group())) return false;
            any = true;
        }
        return any;
    }

    /** The handle for a person of the actor's current scope (issued in this table). */
    String handleOf(Person person) {
        return table.handleFor(person);
    }

    /** True if text still contains a name this object knows (it should not, after {@link #hide}). */
    boolean containsKnownName(String text) {
        if (text == null) return false;
        for (Candidate candidate : candidates) {
            if (candidate.pattern().matcher(text).find()) return true;
        }
        return false;
    }

    /**
     * True if text names someone who was in the actor's scope when this object was made but is not in
     * {@code currentVisible} now (a reporting change or revoked grant during the turn): such text is not shown, as a
     * handle of theirs is not revealed ({@link #reveal}).
     */
    boolean namesSomeoneNoLongerVisible(String text, List<Person> currentVisible) {
        if (text == null) return false;
        Set<String> now = new HashSet<>();
        for (Person person : currentVisible == null ? List.<Person>of() : currentVisible) {
            if (person != null && person.name() != null) now.add(person.key());
        }
        for (Candidate candidate : candidates) {
            if (!now.contains(candidate.person().key()) && candidate.pattern().matcher(text).find()) return true;
        }
        return false;
    }

    /** The handles used in a text, as "P1". */
    static Set<String> handlesIn(String text) {
        Set<String> handles = new LinkedHashSet<>();
        if (text == null) return handles;
        Matcher matcher = HANDLE.matcher(text);
        while (matcher.find()) handles.add("P" + matcher.group(1));
        return handles;
    }

    /**
     * The result of swapping handles for names.
     *
     * @param unresolved handles that were not issued in this session, or whose person is no longer in scope
     */
    record Revealed(String text, Set<String> unresolved, int replaced) {
    }

    /**
     * Swaps each handle for the person's CURRENT name. {@code currentVisible} is read fresh by the caller: a handle
     * resolves only if its person is in that list now, including references known only by name.
     */
    Revealed reveal(String text, List<Person> currentVisible) {
        Map<String, Person> now = new HashMap<>();
        for (Person person : currentVisible == null ? List.<Person>of() : currentVisible) {
            if (person != null && person.name() != null) now.put(person.key(), person);
        }
        Set<String> unresolved = new LinkedHashSet<>();
        int[] replaced = {0};
        Function<String, String> resolve = handle -> {
            String key = table.keyFor(handle);
            if (key == null) return null;
            Person person = now.get(key);
            if (person != null) return person.name();
            // A formerly visible name is not proof that the relationship is still authorized.
            return null;
        };
        Matcher matcher = HANDLE.matcher(text == null ? "" : text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String handle = "P" + matcher.group(1);
            String name = resolve.apply(handle);
            if (name == null) {
                unresolved.add(handle);
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group()));
            } else {
                replaced[0]++;
                matcher.appendReplacement(out, Matcher.quoteReplacement(name));
            }
        }
        matcher.appendTail(out);
        return new Revealed(out.toString(), unresolved, replaced[0]);
    }

    static String normalize(String name) {
        return name == null ? "" : name.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    /** Distinct normalized names, for tests. */
    Set<String> knownNames() {
        Set<String> names = new HashSet<>();
        for (Candidate candidate : candidates) names.add(normalize(candidate.person().name()));
        return names;
    }
}
