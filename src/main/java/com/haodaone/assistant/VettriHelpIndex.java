package com.haodaone.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Every Vettri page (from the frontend menu, exported by Vettri_HRMS_Frontend/scripts/export-help-index.mjs to
 * resources/assistant/vettri-help-index.json) so Ask Vettri can point people to the real page for any feature.
 * Search only returns pages the person is allowed to open.
 */
final class VettriHelpIndex {
    private static final Logger log = LoggerFactory.getLogger(VettriHelpIndex.class);
    private static final String RESOURCE = "/assistant/vettri-help-index.json";
    private static volatile VettriHelpIndex shared;

    record Page(String label, String path, String section, String sectionDescription, List<String> permissions,
                List<String> roles, String howTo) { }

    record Match(Page page, int score) { }

    /** Everyday words people use, mapped to words that appear in page names and sections. */
    private static final Map<String, List<String>> SYNONYMS = Map.ofEntries(
            Map.entry("bulk", List.of("import")), Map.entry("upload", List.of("import")), Map.entry("excel", List.of("import")),
            Map.entry("csv", List.of("import")), Map.entry("staff", List.of("employees", "people")),
            Map.entry("employee", List.of("employees")), Map.entry("people", List.of("employees")),
            Map.entry("salary", List.of("salary", "payroll", "payslips")), Map.entry("pay", List.of("payroll", "payslips", "salary")),
            Map.entry("payslip", List.of("payslips")), Map.entry("ctc", List.of("salary", "structure")),
            Map.entry("holiday", List.of("holidays", "leave")), Map.entry("vacation", List.of("leave")),
            Map.entry("timeoff", List.of("leave")), Map.entry("punch", List.of("attendance")), Map.entry("checkin", List.of("attendance")),
            Map.entry("biometric", List.of("biometric", "devices")), Map.entry("fingerprint", List.of("biometric", "devices")),
            Map.entry("shift", List.of("shifts", "roster")), Map.entry("user", List.of("users", "roles")),
            Map.entry("login", List.of("users", "sign-in")), Map.entry("role", List.of("roles", "users")),
            Map.entry("permission", List.of("roles", "users")), Map.entry("department", List.of("organization")),
            Map.entry("designation", List.of("organization")), Map.entry("location", List.of("organization")),
            Map.entry("office", List.of("organization")), Map.entry("hiring", List.of("recruitment")),
            Map.entry("job", List.of("recruitment", "requirements")), Map.entry("candidate", List.of("recruitment")),
            Map.entry("resign", List.of("exits", "resignation")), Map.entry("resignation", List.of("exits", "resignation")),
            Map.entry("exit", List.of("exits", "full", "final")), Map.entry("settlement", List.of("full", "final", "settlement")),
            Map.entry("appraisal", List.of("performance", "reviews")), Map.entry("review", List.of("reviews", "performance")),
            Map.entry("goal", List.of("okrs")), Map.entry("tax", List.of("tax", "declarations")),
            Map.entry("investment", List.of("tax", "declarations")), Map.entry("loan", List.of("loans")),
            Map.entry("advance", List.of("loans", "advances")), Map.entry("expense", List.of("expenses", "expense")),
            Map.entry("claim", List.of("expenses")), Map.entry("reimbursement", List.of("expenses")),
            Map.entry("letter", List.of("letter", "templates")), Map.entry("offer", List.of("letter", "recruitment")),
            Map.entry("sign", List.of("e-signatures")), Map.entry("esign", List.of("e-signatures")),
            Map.entry("report", List.of("reports")), Map.entry("plan", List.of("billing", "subscription")),
            Map.entry("invoice", List.of("billing")), Map.entry("subscription", List.of("billing")),
            Map.entry("setup", List.of("workspace", "setup")), Map.entry("whatsapp", List.of("whatsapp", "sign-in")),
            Map.entry("announcement", List.of("announcements")), Map.entry("survey", List.of("surveys")),
            Map.entry("onboard", List.of("onboarding")), Map.entry("joining", List.of("onboarding")),
            Map.entry("approve", List.of("approvals")), Map.entry("approval", List.of("approvals")),
            Map.entry("overtime", List.of("overtime")), Map.entry("late", List.of("late", "early")),
            Map.entry("timesheet", List.of("timesheets", "timesheet")), Map.entry("project", List.of("project", "timesheets")),
            Map.entry("audit", List.of("audit")), Map.entry("password", List.of("password", "security")),
            Map.entry("agent", List.of("devices", "software", "activity")), Map.entry("monitor", List.of("activity", "devices")));

    private static final Set<String> STOP = Set.of("how", "do", "i", "can", "the", "a", "an", "to", "in", "on", "for", "of",
            "my", "me", "is", "where", "what", "vettri", "hrms", "please", "guide", "and", "with", "from", "it", "add", "set",
            "up", "create", "new", "manage", "see", "view", "open", "find", "details", "detail", "page", "option");

    /** Verified step-by-step help for pages where the exact buttons were checked against the UI. */
    private static final Map<String, String> HOW_TO = Map.of(
            "/employees/import", "1) Click 'Download Excel Template'. 2) Fill one row per employee (first name, last name, "
                    + "email, joining date, department and designation as named in Vettri). 3) Upload the file and click "
                    + "'Validate Workbook'; every row is checked and errors are shown per row. 4) Click 'Import N employees'. "
                    + "If some rows have errors only the valid rows are imported; fix the rest and upload them again.",
            "/onboarding", "The Setup Assistant walks through company details, departments and job titles, office location, "
                    + "working hours, holidays, HR and manager logins, and employees. Each step has 'Use recommended' and "
                    + "can be skipped and finished later.",
            "/settings/leave", "Leave types are on the first tab; the Holiday Calendar tab holds holidays.");

    private final List<Page> pages;

    private VettriHelpIndex(List<Page> pages) {
        this.pages = List.copyOf(pages);
    }

    static VettriHelpIndex shared() {
        if (shared == null) {
            synchronized (VettriHelpIndex.class) {
                if (shared == null) shared = load(new ObjectMapper());
            }
        }
        return shared;
    }

    static VettriHelpIndex load(ObjectMapper mapper) {
        List<Page> pages = new ArrayList<>();
        try (InputStream in = VettriHelpIndex.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IllegalStateException("missing " + RESOURCE);
            for (JsonNode node : mapper.readTree(in).path("pages")) {
                String path = node.path("path").asText();
                pages.add(new Page(node.path("label").asText(), path, node.path("section").asText(""),
                        node.path("sectionDescription").asText(""), strings(node.path("permissions")), strings(node.path("roles")),
                        HOW_TO.get(path.replaceAll("\\?.*$", ""))));
            }
        } catch (Exception ex) {
            log.warn("Ask Vettri help index not loaded ({})", ex.getClass().getSimpleName());
        }
        return new VettriHelpIndex(pages);
    }

    int size() {
        return pages.size();
    }

    /** Best pages for the question that this person can open, best first. */
    List<Match> search(String query, AssistantContext context, int limit) {
        List<String> words = terms(query);
        if (words.isEmpty()) return List.of();
        return pages.stream()
                .filter(page -> allowed(page, context))
                .map(page -> new Match(page, score(page, words)))
                .filter(match -> match.score() > 0)
                .sorted(Comparator.comparingInt(Match::score).reversed())
                .limit(limit)
                .toList();
    }

    static boolean allowed(Page page, AssistantContext context) {
        boolean permissionOk = page.permissions().isEmpty() || page.permissions().stream().anyMatch(context::hasAuthority);
        boolean roleOk = page.roles().isEmpty() || page.roles().stream().anyMatch(role -> context.roleNames().contains(role) || context.hasAuthority(role));
        return permissionOk && roleOk;
    }

    private static int score(Page page, List<String> words) {
        String label = page.label().toLowerCase(Locale.ROOT);
        String section = (page.section() + " " + page.sectionDescription()).toLowerCase(Locale.ROOT);
        String path = page.path().toLowerCase(Locale.ROOT).replace('-', ' ').replace('/', ' ');
        int score = 0;
        for (String word : words) {
            if (containsWord(label, word)) score += 5;
            else if (path.contains(word)) score += 3;
            else if (containsWord(section, word)) score += 1;
        }
        return score;
    }

    private static boolean containsWord(String text, String word) {
        return (" " + text.replaceAll("[^a-z0-9& -]", " ") + " ").contains(" " + word) ;
    }

    static List<String> terms(String query) {
        List<String> out = new ArrayList<>();
        if (query == null) return out;
        for (String raw : query.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (raw.length() < 2 || STOP.contains(raw)) continue;
            String word = raw.endsWith("s") && raw.length() > 4 && !SYNONYMS.containsKey(raw) ? raw.substring(0, raw.length() - 1) : raw;
            if (!out.contains(word)) out.add(word);
            for (String synonym : SYNONYMS.getOrDefault(word, SYNONYMS.getOrDefault(raw, List.of()))) {
                if (!out.contains(synonym)) out.add(synonym);
            }
        }
        return out;
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array.isArray()) array.forEach(node -> out.add(node.asText()));
        return out;
    }
}
