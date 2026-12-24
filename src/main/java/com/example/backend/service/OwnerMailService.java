package com.example.backend.service;

import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.entity.OwnerMail;
import com.example.backend.entity.User;
import com.example.backend.repository.EmployeeProfileRepository;
import com.example.backend.repository.OwnerMailRepository;
import com.example.backend.repository.OwnerMailRepository.HistoryRow;
import com.example.backend.repository.UserRepository;
import com.example.backend.repository.UserRepository.EmployeeRow;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.api.services.gmail.Gmail;
import com.google.api.services.gmail.model.Message;

import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;

/**
 * OwnerMailService.java  (NEW FILE)
 * ---------------------------------------------------------------------
 * Everything behind the Owner's header "Send Mail" button:
 *
 *   recipients()         who can be mailed (users that have an email) + which group(s) each is in
 *                        (ALL, LEADS, EDITORS, CHECKERS, MODELERS, DESIGN_EST). LEADS = system role LEAD.
 *                        EDITORS / CHECKERS / MODELERS / DESIGN_EST = the custom "Role Name" an admin sets on an
 *                        employee (e.g. "Senior Checker") containing that word.
 *   aiDraft()            asks Groq to write the subject + body
 *   send()               sends one separate email per person FROM THE OWNER'S OWN
 *                        Gmail (the one connected in RFI Settings) and stores one
 *                        history row
 *   history()/detail()   the owner's sent history
 *   delete()/purge()     removes history rows from the database (optionally also
 *                        moves the copies in the owner's Gmail Sent folder to Trash)
 *   inbox()/readInbox()  FORWARD tab: the latest mails of the owner's Gmail (or a Gmail search by
 *                        name / subject / any word) and one mail in full, so its subject + body can
 *                        be dropped into the composer. Read live from Gmail, never stored.
 *
 * Reuses the existing Gmail client cache (GmailEmailService.clientFor) and the
 * Groq settings (ai.groq.key / ai.groq.url / ai.groq.model in application.properties).
 * ---------------------------------------------------------------------
 */
@Service
@Slf4j
public class OwnerMailService {

    public static final int MAX_RECIPIENTS_PER_SEND = 200;
    private static final int MAX_SUBJECT = 300;
    private static final int MAX_BODY = 20_000;
    private static final int MAX_PROMPT = 1_500;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_INBOX_PAGE = 30;
    private static final int MAX_SEARCH_CHARS = 200;
    /** Forwarded text is cut here so subject + note + signature still fit inside MAX_BODY. */
    private static final int MAX_FORWARD_BODY = 15_000;
    private static final Pattern GMAIL_ID_RE = Pattern.compile("^[A-Za-z0-9_-]{6,64}$");

    private static final String COMPANY_NAME = "IK Tangience";
    private static final String COMPANY_TAGLINE = "We Speak Fluent Steel";

    private static final Pattern EMAIL_RE = Pattern.compile("^[^\\s@<>,;]+@[^\\s@<>,;]+\\.[^\\s@<>,;]+$");

    @Value("${ai.groq.key:}")
    private String groqKey;

    @Value("${ai.groq.url:https://api.groq.com/openai/v1/chat/completions}")
    private String groqUrl;

    @Value("${ai.groq.model:openai/gpt-oss-120b}")
    private String groqModel;

    /** Quick-pick groups shown as chips for both "To" and "CC". */
    static final Set<String> GROUPS = Set.of("ALL", "LEADS", "EDITORS", "CHECKERS", "MODELERS", "DESIGN_EST");

    /**
     * Group -> words; the employee is in the group when their custom Role Name contains ANY of them
     * (case-insensitive). Short stems on purpose, so "Modeler", "Modeller" and "Senior Modelers" all match.
     * DESIGN_EST is the single "Designer & Estimator" chip.
     */
    private static final Map<String, List<String>> ROLE_NAME_WORDS = Map.of(
            "EDITORS", List.of("editor"),
            "CHECKERS", List.of("checker"),
            "MODELERS", List.of("model"),
            "DESIGN_EST", List.of("designer", "estimator"));

    private final UserRepository userRepository;
    private final EmployeeProfileRepository profileRepository;
    private final RfiSettingsService rfiSettingsService;
    private final OwnerMailRepository mailRepository;
    private final GmailEmailService gmailEmailService;
    private final RfiInboxMessageReader inboxReader;
    private final ObjectMapper json = new ObjectMapper();
    private final RestTemplate http;

    /** Owners whose send is running right now (stops a double-click sending twice). */
    private final Set<String> sending = ConcurrentHashMap.newKeySet();

    public OwnerMailService(UserRepository userRepository,
                            EmployeeProfileRepository profileRepository,
                            RfiSettingsService rfiSettingsService,
                            OwnerMailRepository mailRepository,
                            GmailEmailService gmailEmailService,
                            RfiInboxMessageReader inboxReader) {
        this.userRepository = userRepository;
        this.profileRepository = profileRepository;
        this.rfiSettingsService = rfiSettingsService;
        this.mailRepository = mailRepository;
        this.gmailEmailService = gmailEmailService;
        this.inboxReader = inboxReader;
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(5_000);
        f.setReadTimeout(45_000);
        this.http = new RestTemplate(f);
    }

    // ───────────────────────── DTOs ─────────────────────────

    public record RecipientView(Long id, String username, String name, String email, String role,
                                String roleName, List<String> groups) {}

    public record DraftView(String subject, String body) {}

    /**
     * Who gets it: any mix of quick groups (ALL/LEADS/EDITORS/CHECKERS/MODELERS/DESIGN_EST) and hand-picked
     * people. excludeIds = people the owner removed from the group selection (optional, may be null).
     */
    public record Spec(List<String> groups, List<Long> userIds, List<Long> excludeIds) {}

    public record SendRequest(String subject, String body, Spec to, Spec cc, Boolean oneEmail, String aiPrompt) {}

    public record SendResult(Long historyId, int total, int sent, int failed, List<String> failedEmails) {}

    public record HistoryItem(Long id, String subject, String audience, int total, int sent, int failed,
                              LocalDateTime createdAt) {}

    public record HistoryPage(List<HistoryItem> items, long totalItems, int page, int totalPages) {}

    public record HistoryDetail(Long id, String subject, String body, String audience, List<String> recipients,
                                List<String> ccRecipients, boolean oneEmail,
                                List<String> failedEmails, int total, int sent, int failed, String aiPrompt,
                                boolean hasGmailCopies, LocalDateTime createdAt) {}

    public record DeleteResult(int deleted, int gmailTrashed) {}

    /** One row of the Forward tab's list (headers + Gmail's short snippet). Dates are epoch millis. */
    public record InboxItem(String messageId, String threadId, String from, String subject, String snippet,
                            Long dateMillis, boolean hasAttachments) {}

    public record InboxPage(List<InboxItem> items, String nextPageToken) {}

    /** One mail in full, ready to be turned into a forward in the composer. */
    public record InboxMail(String messageId, String from, String to, String cc, String subject, Long dateMillis,
                            String bodyText, boolean truncated, List<String> attachments) {}

    // ───────────────────────── Recipients ─────────────────────────

    /** Everyone who has an email on their account, A-Z, with the groups they belong to. */
    public List<RecipientView> recipients() {
        List<EmployeeRow> rows = userRepository.findActiveEmployeeRows();

        // custom Role Names ("Senior Checker") - one light query, no profile pictures loaded
        Map<String, String> roleNames = new HashMap<>();
        List<String> usernames = rows.stream().map(EmployeeRow::getUsername).filter(Objects::nonNull).toList();
        if (!usernames.isEmpty()) {
            profileRepository.findRoleNamesByUsernames(usernames).forEach(rn -> {
                if (rn.getRoleName() != null && !rn.getRoleName().isBlank()) {
                    roleNames.put(rn.getUsername(), rn.getRoleName().trim());
                }
            });
        }

        List<RecipientView> out = new ArrayList<>();
        for (EmployeeRow r : rows) {
            String email = clean(r.getEmail());
            if (email.isEmpty() || !EMAIL_RE.matcher(email).matches()) continue;
            String role = r.getRole() == null ? "USER" : r.getRole().toUpperCase(Locale.ROOT);
            String roleName = roleNames.get(r.getUsername());
            out.add(new RecipientView(r.getId(), r.getUsername(), displayName(r.getUsername()), email,
                    role, roleName, groupsOf(role, roleName)));
        }
        out.sort(Comparator.comparing(v -> v.name().toLowerCase(Locale.ROOT)));
        return out;
    }

    /** Which quick groups a person is in (not including ALL - everyone is in that). */
    private static List<String> groupsOf(String role, String roleName) {
        List<String> g = new ArrayList<>();
        if ("LEAD".equals(role)) g.add("LEADS");
        String rn = roleName == null ? "" : roleName.toLowerCase(Locale.ROOT);
        ROLE_NAME_WORDS.forEach((group, words) -> {
            if (words.stream().anyMatch(rn::contains)) g.add(group);
        });
        return g;
    }

    // ───────────────────────── AI draft ─────────────────────────

    public DraftView aiDraft(String ownerUsername, String instruction, String tone, String audienceLabel) {
        String ask = clean(instruction);
        if (ask.isEmpty()) {
            throw bad("Tell the AI what the email is about first");
        }
        if (ask.length() > MAX_PROMPT) ask = ask.substring(0, MAX_PROMPT);

        String prompt = buildDraftPrompt(ask, clean(tone), clean(audienceLabel), displayName(ownerUsername));
        String raw = callGroq(prompt);
        return parseDraft(raw);
    }

    /**
     * THE PROMPT. Edit this text to change how every AI email is written.
     * The model must answer with one JSON object so the subject and the body
     * can be dropped straight into the form.
     */
    private String buildDraftPrompt(String instruction, String tone, String audience, String ownerName) {
        return "You write emails on behalf of the owner of " + COMPANY_NAME + " (\"" + COMPANY_TAGLINE
                + "\"), a steel detailing company.\n"
                + "The owner is sending this email to: " + (audience.isEmpty() ? "team members" : audience) + ".\n"
                + "Tone: " + (tone.isEmpty() ? "professional and warm" : tone) + ".\n\n"
                + "WHAT THE EMAIL MUST SAY (from the owner):\n" + instruction + "\n\n"
                + "RULES:\n"
                + "- Reply with ONE JSON object only, no markdown, no code fences: "
                + "{\"subject\":\"...\",\"body\":\"...\"}\n"
                + "- subject: clear, under 80 characters, no emojis.\n"
                + "- body: plain text (no markdown, no HTML). Start with \"Hi {{name}},\" exactly like that - "
                + "the system replaces {{name}} with each person's name. Short paragraphs, 80 to 180 words "
                + "unless the owner asked for more or less.\n"
                + "- Use ONLY facts the owner gave. Never invent dates, times, amounts, names, links or policies. "
                + "If something important is missing, keep that part general instead of guessing.\n"
                + "- Write in the same language as the owner's request.\n"
                + "- Do NOT write a closing line, sign-off or signature (no Regards, Thanks or name). "
                + "End after the last sentence of the message; a signature is added automatically.\n";
    }

    private DraftView parseDraft(String raw) {
        String text = raw == null ? "" : raw.trim();
        int a = text.indexOf('{');
        int b = text.lastIndexOf('}');
        if (a >= 0 && b > a) {
            try {
                JsonNode n = json.readTree(text.substring(a, b + 1));
                String subject = n.path("subject").asText("").trim();
                String body = n.path("body").asText("").trim();
                if (!body.isEmpty()) return new DraftView(subject, body);
            } catch (Exception ignored) {
                // fall through to the raw-text fallback
            }
        }
        if (text.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The AI returned nothing. Please try again.");
        return new DraftView("", text);
    }

    /**
     * Finds the Groq key: the Spring property first (ai.groq.key), then the raw environment
     * variables directly. Trims spaces and stray quotes that hosting dashboards sometimes keep.
     */
    private String resolveGroqKey() {
        String k = cleanKey(groqKey);
        if (!k.isEmpty()) return k;
        for (String name : new String[] {"GROQ_API_KEY", "AI_GROQ_KEY", "ai.groq.key", "GROQ_KEY"}) {
            k = cleanKey(System.getenv(name));
            if (!k.isEmpty()) return k;
        }
        return "";
    }

    private static String cleanKey(String v) {
        if (v == null) return "";
        String t = v.trim();
        if (t.length() >= 2 && (t.startsWith("\"") && t.endsWith("\"") || t.startsWith("'") && t.endsWith("'"))) {
            t = t.substring(1, t.length() - 1).trim();
        }
        // an unresolved placeholder like ${GROQ_API_KEY} is not a key
        return t.startsWith("${") ? "" : t;
    }

    private String callGroq(String prompt) {
        final String apiKey = resolveGroqKey();
        if (apiKey.isEmpty()) {
            log.error("Groq key missing. ai.groq.key property length={}, env GROQ_API_KEY present={}",
                    groqKey == null ? -1 : groqKey.length(), System.getenv("GROQ_API_KEY") != null);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Groq API key is not configured (set ai.groq.key / GROQ_API_KEY)");
        }
        Map<String, Object> body = new HashMap<>();
        body.put("model", groqModel);
        body.put("temperature", 0.6);
        // gpt-oss models "think" first and those tokens count toward the limit, so leave room for the email itself
        body.put("max_tokens", 2500);
        if (groqModel != null && groqModel.contains("gpt-oss")) {
            body.put("reasoning_effort", "low");
        }
        body.put("messages", List.of(Map.of("role", "user", "content", prompt)));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);
        try {
            ResponseEntity<String> res = http.exchange(groqUrl, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
            JsonNode root = json.readTree(res.getBody());
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            if (content.isMissingNode() || content.asText().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The AI returned an empty answer");
            }
            return content.asText();
        } catch (HttpStatusCodeException e) {
            int code = e.getStatusCode().value();
            log.warn("Groq returned {}: {}", code, e.getResponseBodyAsString());   // key is never logged
            if (code == 429) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "The AI service is busy right now. Please try again in a minute.");
            }
            if (code == 401 || code == 403) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Groq rejected the API key (" + code + "). Check ai.groq.key / GROQ_API_KEY on your host.");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI error " + code + " (see server log for details)");
        } catch (ResourceAccessException e) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "The AI service timed out. Please try again.");
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not read the AI answer");
        }
    }

    // ───────────────────────── Send ─────────────────────────

    public SendResult send(String ownerUsername, SendRequest req) {
        final String subject = clean(req.subject()).replaceAll("[\\r\\n]+", " ");
        final String body = req.body() == null ? "" : req.body().trim();
        if (subject.isEmpty()) throw bad("Subject is required");
        if (body.isEmpty()) throw bad("Email body is required");
        if (subject.length() > MAX_SUBJECT) throw bad("Subject is too long");
        if (body.length() > MAX_BODY) throw bad("Email body is too long");

        final User owner = userRepository.findByUsername(ownerUsername)
                .orElseThrow(() -> bad("No account found for: " + ownerUsername));
        if (!rfiSettingsService.hasValidSettings(owner.getId())) {
            throw bad("Connect your Gmail account (email, Client ID, Client Secret and token) in RFI Settings first");
        }

        final List<RecipientView> everyone = recipients();
        final Map<String, RecipientView> toMap = resolve(ownerUsername, req.to(), everyone);
        final Map<String, RecipientView> ccMap = resolve(ownerUsername, req.cc(), everyone);
        ccMap.keySet().removeAll(toMap.keySet());           // someone in both lists is only a "To"
        if (toMap.isEmpty()) throw bad("Choose who to send it to (the To field is empty)");

        final List<RecipientView> toList = new ArrayList<>(toMap.values());
        final List<RecipientView> ccList = new ArrayList<>(ccMap.values());
        final int total = toList.size() + ccList.size();
        if (total > MAX_RECIPIENTS_PER_SEND) {
            throw bad("Too many recipients (max " + MAX_RECIPIENTS_PER_SEND + " per send)");
        }
        final boolean one = Boolean.TRUE.equals(req.oneEmail());
        final String audience = audienceCode(req.to());

        if (!sending.add(ownerUsername)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A send is already in progress. Please wait for it to finish.");
        }
        try {
            final String token = rfiSettingsService.getDecryptedToken(owner.getId());
            final String fromEmail = rfiSettingsService.getGmailEmail(owner.getId());
            final String clientId = rfiSettingsService.getGmailClientId(owner.getId());
            final String clientSecret = rfiSettingsService.getDecryptedClientSecret(owner.getId());
            final String fromName = displayName(ownerUsername);

            final Gmail gmail;
            try {
                gmail = GmailEmailService.clientFor(token, clientId, clientSecret);
            } catch (Exception e) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not connect to your Gmail: " + e.getMessage());
            }

            List<String> okTo = new ArrayList<>();
            List<String> okCc = new ArrayList<>();
            List<String> failedEmails = new ArrayList<>();
            List<String> gmailIds = new ArrayList<>();
            String firstError = null;

            if (one) {
                // ONE email: everyone visible in To / CC. {{name}} -> "team" ("Hi team,").
                List<String> toEmails = toList.stream().map(RecipientView::email).toList();
                List<String> ccEmails = ccList.stream().map(RecipientView::email).toList();
                try {
                    String id = sendMime(gmail, fromEmail, fromName, toEmails, ccEmails,
                            personalize(subject, "team"), personalize(body, "team"));
                    okTo.addAll(toEmails);
                    okCc.addAll(ccEmails);
                    if (id != null) gmailIds.add(id);
                } catch (Exception e) {
                    failedEmails.addAll(toEmails);
                    failedEmails.addAll(ccEmails);
                    firstError = e.getMessage();
                    log.warn("Owner mail (single email) failed: {}", e.getMessage());
                }
            } else {
                // A separate email per person (nobody sees anyone else). CC people get one copy each.
                for (RecipientView r : toList) {
                    try {
                        String id = sendMime(gmail, fromEmail, fromName, List.of(r.email()), List.of(),
                                personalize(subject, r.name()), personalize(body, r.name()));
                        okTo.add(r.email());
                        if (id != null) gmailIds.add(id);
                    } catch (Exception e) {
                        failedEmails.add(r.email());
                        if (firstError == null) firstError = e.getMessage();
                        log.warn("Owner mail to {} failed: {}", r.email(), e.getMessage());
                    }
                }
                for (RecipientView r : ccList) {
                    try {
                        String id = sendMime(gmail, fromEmail, fromName, List.of(r.email()), List.of(),
                                personalize(subject, r.name()), personalize(body, r.name()));
                        okCc.add(r.email());
                        if (id != null) gmailIds.add(id);
                    } catch (Exception e) {
                        failedEmails.add(r.email());
                        if (firstError == null) firstError = e.getMessage();
                        log.warn("Owner mail (cc copy) to {} failed: {}", r.email(), e.getMessage());
                    }
                }
            }

            int okCount = okTo.size() + okCc.size();
            if (okCount == 0) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Nothing was sent. " + (firstError == null ? "" : "Gmail said: " + firstError));
            }

            OwnerMail row = new OwnerMail();
            row.setSentBy(ownerUsername);
            row.setSubject(subject);
            row.setBody(body);
            row.setAudience(audience);
            row.setRecipientsJson(toJson(okTo));
            row.setCcJson(toJson(okCc));
            row.setOneEmail(one);
            row.setFailedJson(toJson(failedEmails));
            row.setTotalCount(total);
            row.setSentCount(okCount);
            row.setFailedCount(failedEmails.size());
            row.setAiPrompt(blankToNull(truncate(clean(req.aiPrompt()), MAX_PROMPT)));
            row.setGmailMessageIdsJson(toJson(gmailIds));
            OwnerMail saved = mailRepository.save(row);

            return new SendResult(saved.getId(), total, okCount, failedEmails.size(), failedEmails);
        } finally {
            sending.remove(ownerUsername);
        }
    }

    private String sendMime(Gmail gmail, String fromEmail, String fromName,
                            List<String> to, List<String> cc, String subject, String bodyText) throws Exception {
        MimeMessage mime = new MimeMessage(Session.getDefaultInstance(new Properties()));
        mime.setFrom(new InternetAddress(fromEmail, fromName, "UTF-8"));
        for (String t : to) mime.addRecipient(jakarta.mail.Message.RecipientType.TO, new InternetAddress(t));
        for (String c : cc) mime.addRecipient(jakarta.mail.Message.RecipientType.CC, new InternetAddress(c));
        mime.setSubject(subject, "UTF-8");
        mime.setText(bodyText, "UTF-8");

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        mime.writeTo(buf);
        Message m = new Message();
        m.setRaw(Base64.getUrlEncoder().encodeToString(buf.toByteArray()));
        Message sent = gmail.users().messages().send("me", m).execute();
        return sent.getId();
    }

    /** Groups + hand-picked people -> unique people by email. The owner's own account is skipped for group picks. */
    private Map<String, RecipientView> resolve(String ownerUsername, Spec spec, List<RecipientView> everyone) {
        Map<String, RecipientView> out = new LinkedHashMap<>();
        if (spec == null) return out;
        Set<String> groups = cleanGroups(spec.groups());
        Set<Long> ids = spec.userIds() == null ? Set.of()
                : spec.userIds().stream().filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        Set<Long> excluded = spec.excludeIds() == null ? Set.of()
                : spec.excludeIds().stream().filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        for (RecipientView r : everyone) {
            boolean self = r.username().equalsIgnoreCase(ownerUsername);
            boolean byGroup = !self && !excluded.contains(r.id())
                    && (groups.contains("ALL") || r.groups().stream().anyMatch(groups::contains));
            if (byGroup || ids.contains(r.id())) out.putIfAbsent(r.email().toLowerCase(Locale.ROOT), r);
        }
        return out;
    }

    private static Set<String> cleanGroups(List<String> groups) {
        Set<String> out = new java.util.LinkedHashSet<>();
        if (groups != null) {
            for (String g : groups) {
                String v = g == null ? "" : g.trim().toUpperCase(Locale.ROOT);
                if (GROUPS.contains(v)) out.add(v);
            }
        }
        return out;
    }

    /** Short label stored on the history row. */
    private static String audienceCode(Spec to) {
        Set<String> groups = cleanGroups(to == null ? null : to.groups());
        boolean hasIds = to != null && to.userIds() != null && !to.userIds().isEmpty();
        if (groups.isEmpty()) return "SELECTED";
        if (groups.size() == 1 && !hasIds) return groups.iterator().next();
        return "MIXED";
    }

    // ───────────────────────── History ─────────────────────────

    public HistoryPage history(String ownerUsername, int page, int size) {
        int p = Math.max(page, 0);
        int s = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        Page<HistoryRow> rows = mailRepository.findBySentByOrderByCreatedAtDesc(ownerUsername, PageRequest.of(p, s));
        List<HistoryItem> items = rows.getContent().stream()
                .map(r -> new HistoryItem(r.getId(), r.getSubject(), r.getAudience(), r.getTotalCount(),
                        r.getSentCount(), r.getFailedCount(), r.getCreatedAt()))
                .toList();
        return new HistoryPage(items, rows.getTotalElements(), p, rows.getTotalPages());
    }

    public HistoryDetail detail(String ownerUsername, Long id) {
        OwnerMail m = mailRepository.findByIdAndSentBy(id, ownerUsername)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Email not found"));
        List<String> gmailIds = fromJson(m.getGmailMessageIdsJson());
        return new HistoryDetail(m.getId(), m.getSubject(), m.getBody(), m.getAudience(),
                fromJson(m.getRecipientsJson()), fromJson(m.getCcJson()), Boolean.TRUE.equals(m.getOneEmail()),
                fromJson(m.getFailedJson()),
                m.getTotalCount(), m.getSentCount(), m.getFailedCount(), m.getAiPrompt(),
                !gmailIds.isEmpty(), m.getCreatedAt());
    }

    // ───────────────────────── Forward (read the owner's Gmail) ─────────────────────────

    /**
     * The Forward tab's list. Empty search = the latest mails in the inbox. Otherwise the text is handed to
     * Gmail's own search, so a name, an address, a subject or any word in the mail finds it (older mail too).
     * Header + snippet only, one page at a time, nothing is stored.
     */
    public InboxPage inbox(String ownerUsername, String search, String pageToken, int size) {
        GmailCreds c = gmailCreds(ownerUsername);
        String q = clean(search).replaceAll("[\\r\\n]+", " ");
        if (q.length() > MAX_SEARCH_CHARS) q = q.substring(0, MAX_SEARCH_CHARS);
        String query = q.isEmpty() ? "in:inbox" : q;
        int n = Math.min(Math.max(size, 1), MAX_INBOX_PAGE);
        try {
            GmailEmailService.InboxMetaPage page = gmailEmailService.listInboxPage(
                    c.token(), c.clientId(), c.clientSecret(), query, blankToNull(clean(pageToken)), n);
            List<InboxItem> items = page.items().stream()
                    .map(m -> new InboxItem(m.messageId(), m.threadId(), clean(m.from()),
                            clean(m.subject()), clean(m.snippet()), millis(m.date()), m.likelyHasAttachments()))
                    .toList();
            return new InboxPage(items, page.nextPageToken());
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Owner mail inbox read failed: {}", e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Could not read your Gmail inbox: " + e.getMessage()
                            + " (the connected Gmail token needs read permission)");
        }
    }

    /** One mail in full (real body, quoted history kept) for the Forward tab. */
    public InboxMail readInbox(String ownerUsername, String messageId) {
        String id = clean(messageId);
        if (!GMAIL_ID_RE.matcher(id).matches()) throw bad("Invalid message id");
        GmailCreds c = gmailCreds(ownerUsername);
        try {
            var m = inboxReader.read(id, c.token(), c.clientId(), c.clientSecret());
            String text = m.getBodyText() == null ? "" : m.getBodyText().trim();
            boolean cut = m.isTruncated();
            if (text.length() > MAX_FORWARD_BODY) {
                text = text.substring(0, MAX_FORWARD_BODY).trim() + "\n\n[... message truncated ...]";
                cut = true;
            }
            Long when = null;
            try {
                if (m.getDate() != null) {
                    when = millis(LocalDateTime.parse(m.getDate()));
                }
            } catch (Exception ignored) {
                // no date shown
            }
            List<String> files = m.getAttachments() == null ? List.of()
                    : m.getAttachments().stream().map(a -> a.getFilename()).filter(Objects::nonNull).toList();
            return new InboxMail(m.getMessageId(), clean(m.getFrom()), clean(m.getTo()), clean(m.getCc()),
                    clean(m.getSubject()), when, text, cut, files);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Owner mail: reading Gmail message {} failed: {}", id, e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not open that email: " + e.getMessage());
        }
    }

    private record GmailCreds(String token, String clientId, String clientSecret) {}

    private GmailCreds gmailCreds(String ownerUsername) {
        User owner = userRepository.findByUsername(ownerUsername)
                .orElseThrow(() -> bad("No account found for: " + ownerUsername));
        if (!rfiSettingsService.hasValidSettings(owner.getId())) {
            throw bad("Connect your Gmail account (email, Client ID, Client Secret and token) in RFI Settings first");
        }
        return new GmailCreds(
                rfiSettingsService.getDecryptedToken(owner.getId()),
                rfiSettingsService.getGmailClientId(owner.getId()),
                rfiSettingsService.getDecryptedClientSecret(owner.getId()));
    }

    private static Long millis(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    // ───────────────────────── Delete ─────────────────────────

    /** Removes the rows from the database. alsoGmail = also trash the copies in the owner's Gmail. */
    public DeleteResult delete(String ownerUsername, List<Long> ids, boolean alsoGmail) {
        if (ids == null || ids.isEmpty()) throw bad("Nothing selected");
        List<Long> distinct = ids.stream().distinct().toList();

        int trashed = 0;
        if (alsoGmail) {
            trashed = trashInGmail(ownerUsername, mailRepository.findBySentByAndIdIn(ownerUsername, distinct));
        }
        int deleted = mailRepository.deleteByIds(ownerUsername, distinct);
        return new DeleteResult(deleted, trashed);
    }

    /** Deletes everything older than N days. */
    public DeleteResult purge(String ownerUsername, int days, boolean alsoGmail) {
        if (days < 0 || days > 3650) throw bad("Days must be between 0 and 3650");
        List<Long> ids = mailRepository.findIdsOlderThan(ownerUsername, LocalDateTime.now().minusDays(days));
        if (ids.isEmpty()) return new DeleteResult(0, 0);
        return delete(ownerUsername, ids, alsoGmail);
    }

    /** Best effort: needs Gmail "modify" permission on the owner's token; failures never block the DB delete. */
    private int trashInGmail(String ownerUsername, List<OwnerMail> mails) {
        int count = 0;
        try {
            User owner = userRepository.findByUsername(ownerUsername).orElse(null);
            if (owner == null || !rfiSettingsService.hasValidSettings(owner.getId())) return 0;
            Gmail gmail = GmailEmailService.clientFor(
                    rfiSettingsService.getDecryptedToken(owner.getId()),
                    rfiSettingsService.getGmailClientId(owner.getId()),
                    rfiSettingsService.getDecryptedClientSecret(owner.getId()));
            for (OwnerMail m : mails) {
                for (String gid : fromJson(m.getGmailMessageIdsJson())) {
                    try {
                        gmail.users().messages().trash("me", gid).execute();
                        count++;
                    } catch (Exception e) {
                        log.warn("Could not trash Gmail message {}: {}", gid, e.getMessage());
                        return count; // most likely a missing permission - stop hammering Gmail
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Gmail trash skipped: {}", e.getMessage());
        }
        return count;
    }

    // ───────────────────────── helpers ─────────────────────────

    private static String personalize(String text, String name) {
        return text.replace("{{name}}", name).replace("{{ name }}", name);
    }

    /** "john_doe" / "JohnDoe" -> "John Doe" (same rule the header uses). */
    static String displayName(String username) {
        if (username == null) return "";
        String s = username.contains(" ") ? username : username.replaceAll("([A-Z])", " $1").replace('_', ' ');
        StringBuilder out = new StringBuilder();
        for (String w : s.trim().split("\\s+")) {
            if (w.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase(Locale.ROOT));
        }
        return out.toString();
    }

    private String toJson(List<String> list) {
        try {
            return json.writeValueAsString(list == null ? List.of() : list);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> fromJson(String s) {
        if (s == null || s.isBlank()) return List.of();
        try {
            return json.readValue(s, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static ResponseStatusException bad(String msg) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
    }
}