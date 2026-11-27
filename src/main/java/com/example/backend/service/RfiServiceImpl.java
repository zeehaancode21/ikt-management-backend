package com.example.backend.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.Exception.ResourceNotFoundException;
import com.example.backend.dto.RfiEmailPreviewDto;
import com.example.backend.dto.RfiTimelineEventDto;
import com.example.backend.entity.Attachment;
import com.example.backend.entity.ProjectStatus;
import com.example.backend.entity.Rfi;
import com.example.backend.entity.RfiDiscipline;
import com.example.backend.entity.RfiPriority;
import com.example.backend.entity.RfiEmailAddressType;
import com.example.backend.entity.RfiEmailDirection;
import com.example.backend.entity.RfiActionSource;
import com.example.backend.entity.RfiEmailMessage;
import com.example.backend.entity.RfiInternalStage;
import com.example.backend.entity.RfiParticipantRole;
import com.example.backend.entity.RfiStatus;
import com.example.backend.entity.RfiStatusHistory;
import com.example.backend.entity.RfiTeamType;
import com.example.backend.entity.User;
import com.example.backend.repository.AttachmentRepository;
import com.example.backend.repository.ProjectStatusRepository;
import com.example.backend.repository.RfiEmailMessageRepository;
import com.example.backend.repository.RfiRepository;
import com.example.backend.repository.RfiStatusHistoryRepository;
import com.example.backend.repository.UserRepository;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class RfiServiceImpl implements RfiService {

    // One shared definition of a valid email (see RfiAccessService#VALID_EMAIL).
    private static final java.util.regex.Pattern EMAIL_PATTERN = RfiAccessService.VALID_EMAIL;

    private static final DateTimeFormatter SUBJECT_DATE_FORMAT
            = DateTimeFormatter.ofPattern("MM-dd-yy");

    // A number followed by a dot at the very start of a project name ("20. Tower A").
    // "20 Tower A" (no dot) is NOT matched and stays as is.
    private static final java.util.regex.Pattern LEADING_NUMBER_DOT
            = java.util.regex.Pattern.compile("^\\d+\\s*\\.\\s*");

    private static final String EMAIL_BODY_TEMPLATE =
        "Sir,%n%nPlease find the attached %s.%n%nKindly review and advise.%n%nThank you.";

    @Autowired
    private RfiRepository rfiRepository;

    @Autowired
    private ProjectStatusRepository projectStatusRepository;

    @Autowired
    private FileStorageService fileStorageService;

    // Makes sent files live in the Gmail thread instead of being copied into the database.
    @Autowired
    private GmailAttachmentService gmailAttachmentService;

    @Autowired
    private GmailEmailService emailService;

    @Autowired
    private AttachmentRepository attachmentRepository;

    @Autowired
    private RfiEmailMessageRepository rfiEmailMessageRepository;

    @Autowired
    private RfiStatusHistoryRepository rfiStatusHistoryRepository;

    // Added so an RFI can be sent/replied-to using the ACTING USER's own
    // connected Gmail account (RfiSettings), instead of the single account
    // GmailEmailService falls back to via GMAIL_REFRESH_TOKEN.
    //
    // Also backs the "RFI Settings" TO/CC address book: TO/CC contacts are
    // now stored as JSON columns on rfi_settings (RfiSettings#emailToContactsJson /
    // #emailCcContactsJson) instead of the old separate rfi_email_contacts
    // table, so recordUsage below goes through this service too.
    @Autowired
    private RfiSettingsService rfiSettingsService;

    @Autowired
    private UserRepository userRepository;

    // Notifies any CC'd employee (in-app + push) on every RFI update, in
    // addition to the actual CC'd email — see its javadoc for the
    // "CC'd = in the loop, not-CC'd = history only" distinction.
    @Autowired
    private RfiCcNotificationService rfiCcNotificationService;

    // Who is allowed to act on an RFI (To/CC list) - see RfiAccessService.
    @Autowired
    private RfiAccessService rfiAccessService;

    // The single place that changes an RFI's status + writes history + notifies.
    @Autowired
    private RfiStatusTransitionService rfiStatusTransitionService;

    // Parks a new RFI number while its email is being sent (so the project is not locked meanwhile).
    @Autowired
    private RfiNumberReservations rfiNumberReservations;

    // Also used to stop a double "Approve & Send" across servers (shared database claim).
    @Autowired
    private SubmitDeduplicator submitDeduplicator;

    // Keeps the public client share pages live: told whenever an RFI is created or its
    // priority changes (status changes are announced from RfiStatusTransitionService).
    @Autowired
    private PublicRfiShareService publicRfiShareService;

    // ── Limits: a file is held in memory about 3-4x its size while it is sent (bytes + MIME buffer
    // + base64 text), which matters on a small instance. Override in application.properties.
    @Value("${app.rfi.max-attachment-bytes:10485760}")
    private long maxAttachmentBytes = 10L * 1024 * 1024;

    @Value("${app.rfi.max-followup-total-bytes:20971520}")
    private long maxFollowUpTotalBytes = 20L * 1024 * 1024;

    // ── "Without mail" (in-app only) RFIs: there is NO Gmail copy of a file, so the bytes live in the
    // database. These smaller limits keep that small (raise them in application.properties if needed).
    @Value("${app.rfi.in-app.max-attachment-bytes:3145728}")
    private long inAppMaxAttachmentBytes = 3L * 1024 * 1024;

    @Value("${app.rfi.in-app.max-followup-total-bytes:6291456}")
    private long inAppMaxFollowUpBytes = 6L * 1024 * 1024;

    // The email that is SENT is never cut; only the copy kept in the database is capped.
    @Value("${app.rfi.stored-body-max-chars:20000}")
    private int storedBodyMaxChars = EmailBodyCleaner.DEFAULT_MAX_CHARS;

    @Autowired
    private PendingSaveRetrier pendingSaveRetrier;

    @Autowired
    private RfiEmailAliasService emailAliasService;

    // ── Short database transactions only. Gmail calls run with NO transaction (and no pooled
    // connection) open - see createAndSendRfi / sendFollowUpAndTransition.
    @Autowired
    private PlatformTransactionManager transactionManager;

    private volatile TransactionTemplate txTemplate;

    private TransactionTemplate tx() {
        TransactionTemplate t = txTemplate;
        if (t == null) {
            t = new TransactionTemplate(transactionManager);
            txTemplate = t;
        }
        return t;
    }

    // ── One create at a time per project: "read highest number, add one" is not atomic, and the
    // number is already inside the email subject before the row is saved. Striped locks keep
    // memory fixed (64 locks). This covers a single backend instance; the unique index
    // (project_name, rfi_number) is the safety net if you ever run more than one.
    private static final int LOCK_STRIPES = 64;
    private static final long PROJECT_LOCK_WAIT_SECONDS = 15;   // lock now only covers picking a number (milliseconds)
    private final ReentrantLock[] projectLocks = createLocks();

    private static ReentrantLock[] createLocks() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    private ReentrantLock lockFor(String projectName) {
        int h = projectName == null ? 0 : projectName.trim().toLowerCase().hashCode();
        return projectLocks[Math.floorMod(h, LOCK_STRIPES)];
    }

    /**
     * Runs the database part that follows an email that has ALREADY gone out (plain version: if every
     * retry fails the user gets an error telling them NOT to send again).
     */
    private <T> T persistAfterSend(String what, GmailSendResult sent, Supplier<T> action) {
        return persistAfterSend(what, sent, action, null, null);
    }

    /** Waits (ms) between the immediate save attempts: 5 attempts in total, about 7 seconds at most. */
    private static final long[] SAVE_RETRY_WAITS_MS = {300L, 1000L, 2000L, 4000L};

    /**
     * Runs the database part that follows an email that has ALREADY gone out.
     *
     * 1. Tries the save up to 5 times with growing waits.
     * 2. If it still fails and a {@code placeholder} is given, the save is parked in PendingSaveRetrier (retried
     *    every 30 s for about an hour) and the placeholder is returned, so the user sees "sent" - never an error -
     *    and has no reason to send again. The email is never resent; only the save is repeated.
     * 3. Without a placeholder the old behaviour stays: an error that says NOT to send again.
     *
     * @param placeholder     what to return to the caller while the save is still pending (may be null)
     * @param afterLateSave   runs once if the parked save finally succeeds (may be null)
     */
    private <T> T persistAfterSend(String what, GmailSendResult sent, Supplier<T> action,
                                   Supplier<T> placeholder, Runnable afterLateSave) {
        RuntimeException last = null;
        // FIX: when a placeholder exists the slow retries run in the BACKGROUND (PendingSaveRetrier), so the
        // request thread only waits for ONE quick retry (300 ms) instead of up to ~7 s.
        final int maxAttempts = placeholder != null ? 2 : SAVE_RETRY_WAITS_MS.length + 1;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException e) {
                last = e;
                log.warn("Saving {} after the email was sent failed (attempt {}): {}", what, attempt, e.toString());
                if (attempt < maxAttempts) {
                    try {
                        java.lang.Thread.sleep(SAVE_RETRY_WAITS_MS[attempt - 1]);
                    } catch (InterruptedException ie) {
                        java.lang.Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        log.error("EMAIL SENT BUT NOT SAVED YET: {} gmailMessageId={} gmailThreadId={} - {}",
                what, sent.getMessageId(), sent.getThreadId(),
                placeholder != null ? "the save is queued and retried in the background; do NOT resend."
                                    : "restore this record manually, do NOT resend.", last);
        if (placeholder != null) {
            pendingSaveRetrier.enqueue(what, sent.getMessageId(), sent.getThreadId(),
                    () -> action.get(), afterLateSave);
            return placeholder.get();
        }
        throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "The email for " + what + " was sent, but saving it failed. Do NOT send it again - "
                        + "contact the admin (Gmail message " + sent.getMessageId() + ").");
    }

    /**
     * Refresh token + Gmail address/name + OAuth Client ID/Secret for
     * whichever account an email should actually send from — ALL of it
     * pulled from the acting user's own RFI Settings, so sending/replying
     * never depends on application.properties (GMAIL_CLIENT_ID /
     * GMAIL_CLIENT_SECRET) anymore.
     */
    private static final class SenderCredentials {
        final Long userId;
        final String refreshToken;
        final String fromEmail;
        final String clientId;
        final String clientSecret;
        SenderCredentials(Long userId, String refreshToken, String fromEmail, String clientId, String clientSecret) {
            this.userId = userId;
            this.refreshToken = refreshToken;
            this.fromEmail = fromEmail;
            this.clientId = clientId;
            this.clientSecret = clientSecret;
        }
    }

    /**
     * Resolves the Gmail account a given user should send/reply as, from
     * their own RfiSettings row (set up on the "RFI Settings" screen) —
     * including that user's own OAuth Client ID/Secret, not the single
     * globally-configured application.properties pair.
     *
     * NOTE: assumes UserRepository has findByUsername(String) and that the
     * `username` passed in (createAndSendRfi's `sentBy` / resubmit/reopen's
     * `performedBy`) is that same username field — check this matches
     * whatever your JWT auth actually stores as the current user's name.
     */
    private SenderCredentials resolveSenderCredentials(String username) {
        if (username == null || username.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Could not determine who is sending this RFI");
        }
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "No account found for: " + username));

        if (!rfiSettingsService.hasValidSettings(user.getId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Connect your Gmail account (email, Client ID, Client Secret and token) "
                            + "in RFI Settings before sending an RFI");
        }

        String token = rfiSettingsService.getDecryptedToken(user.getId());
        String fromEmail = rfiSettingsService.getGmailEmail(user.getId());
        String clientId = rfiSettingsService.getGmailClientId(user.getId());
        String clientSecret = rfiSettingsService.getDecryptedClientSecret(user.getId());
        return new SenderCredentials(user.getId(), token, fromEmail, clientId, clientSecret);
    }

    /** Comma/semicolon separated -> trimmed, de-duped, blank-filtered list. */
    private static List<String> parseCcList(String ccEmails) {
        List<String> result = new ArrayList<>();
        if (ccEmails == null || ccEmails.isBlank()) {
            return result;
        }
        for (String raw : ccEmails.split("[,;]")) {
            String trimmed = raw.trim();
            if (!trimmed.isEmpty() && !result.contains(trimmed)) {
                result.add(trimmed);
            }
        }
        return result;
    }

    /**
     * Retrieves all RFIs for a specific project filtered by team type and
     * discipline.
     */
    @Override
    public List<Rfi> getRfisByProject(String projectName, RfiTeamType teamType, RfiDiscipline discipline, RfiPriority priority) {
        if (projectName == null || projectName.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project name is required");
        }

        // PERFORMANCE: one database round-trip fewer on every list load. The RFIs are read first; the
        // "does this project exist?" check (a cheap EXISTS, no entity) only runs when nothing came back,
        // which is the only case where the answer changes the result (404 instead of an empty list).
        List<Rfi> rfis = rfiRepository.findByProjectNameWithFilters(projectName, teamType, discipline, priority);
        if (rfis.isEmpty() && !projectStatusRepository.existsByProjectName(projectName)) {
            throw new ResourceNotFoundException("Project not found: " + projectName);
        }
        return rfis;
    }

    /**
     * Retrieves the RFIs of EVERY project (newest first), filtered by team type,
     * discipline and priority. Backs the "All projects" view of the RFI dashboard.
     * One query, attachments joined in (no N+1).
     */
    @Override
    @Transactional(readOnly = true)
    public List<Rfi> getAllRfis(RfiTeamType teamType, RfiDiscipline discipline, RfiPriority priority) {
        return rfiRepository.findAllWithFilters(teamType, discipline, priority);
    }

    /**
     * Changes an RFI's priority. Deliberately does NOT go through RfiStatusHistory:
     * that table records status transitions (new_status is NOT NULL), and priority is
     * plain metadata, so it must not send email, touch the thread, or move the status.
     */
    @Override
    @Transactional
    public Rfi updatePriority(Long rfiId, RfiPriority priority, String changedBy) {
        if (priority == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Priority is required");
        }
        if (rfiId == null || rfiId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Valid RFI ID is required");
        }
        // Row lock (see RfiRepository#findByIdForUpdate): no other change can overwrite this one.
        Rfi rfi = rfiRepository.findByIdForUpdate(rfiId)
                .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));
        RfiPriority previous = rfi.getPriority();
        if (previous == priority) {
            return rfi;
        }
        rfi.setPriority(priority);
        Rfi saved = rfiRepository.save(rfi);
        publicRfiShareService.evictProjectAfterCommit(saved.getProjectName());
        log.info("RFI {} priority changed {} -> {} by {}", saved.getRfiNumber(), previous, priority, changedBy);
        return saved;
    }

    /**
     * Retrieves a specific RFI by its ID.
     */
    @Override
    public Rfi getRfiById(Long id) {
        if (id == null || id <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Valid RFI ID is required");
        }

        return rfiRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + id));
    }

    /**
     * Read-only preview of the generated email subject + default body for a
     * would-be RFI on this project — same format createAndSendRfi falls back
     * to, but computed without persisting anything or consuming an RFI
     * number. Backs the editable email-body preview on the "New RFI" form.
     */
    @Override
    public RfiEmailPreviewDto previewEmail(String projectName, String subject, Integer startingNumber) {
        return previewEmail(projectName, subject, startingNumber, RfiTeamType.EXTERNAL);
    }

    @Override
    public RfiEmailPreviewDto previewEmail(String projectName, String subject, Integer startingNumber, RfiTeamType teamType) {
        if (projectName == null || projectName.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project name is required");
        }
        // PERFORMANCE: this runs (debounced) while the user types the subject, and it used to cost 5 database
        // round-trips (whole project row, RFI numbers, reservations, then the numbers and reservations AGAIN
        // for "has existing RFIs"). Now: the numbers and the reservations are read ONCE and both answers are
        // derived from them. The project-exists check only runs when the project has no RFIs yet.
        final List<String> allNumbers = rfiRepository.findRfiNumbersByProjectName(projectName);
        if (allNumbers.isEmpty() && !projectStatusRepository.existsByProjectName(projectName)) {
            throw new ResourceNotFoundException("Project not found: " + projectName);
        }

        validateStartingNumber(startingNumber);
        final List<String> reserved = rfiNumberReservations.reservedNumbers(projectName);
        String previewSubject = (subject == null || subject.isBlank()) ? "Subject" : subject.trim();
        // Old RFIs keep the number they had: the numbering must not "fill the gaps" between them. Only asked
        // when the project has RFIs at all, so the common first-RFI preview costs nothing extra.
        final List<String> legacyNumbers = allNumbers.isEmpty()
                ? List.of() : rfiRepository.findLegacyRfiNumbersByProjectName(projectName);
        String rfiNumber = nextRfiNumber(startingNumber, teamType, allNumbers, reserved, legacyNumbers);
        String generatedEmailSubject = buildGeneratedEmailSubject(projectName, rfiNumber, previewSubject);
        String emailBody = defaultEmailBody(projectName, rfiNumber, previewSubject);
        // Same rule the numbering really uses (a cancelled iRFI#005-C has given its number back), so the
        // form shows the starting-number box exactly when the server would honour it.
        boolean hasExisting = !reserved.isEmpty() || allNumbers.stream().anyMatch(n -> !isCancelledNumber(n));
        return new RfiEmailPreviewDto(generatedEmailSubject, emailBody, rfiNumber, hasExisting);
    }

    /**
     * The number text to put in the email subject. Normally the RFI number itself. When another RFI of the
     * project already has exactly the same generated subject (a recycled number after a cancel), "-R2",
     * "-R3"... is added right after the number. It goes in the MIDDLE on purpose: Gmail's subject search
     * is a "contains" search, so a tag at the end would still match the older RFI's thread.
     */
    private String subjectNumberFor(String projectName, String rfiNumber, String subject) {
        Set<String> used = new HashSet<>();
        for (String s : rfiRepository.findGeneratedSubjectsByProjectName(projectName)) {
            if (s != null) {
                used.add(s.trim().toLowerCase());
            }
        }
        String tag = rfiNumber;
        for (int n = 2; used.contains(buildGeneratedEmailSubject(projectName, tag, subject).trim().toLowerCase()); n++) {
            tag = rfiNumber + "-R" + n;
        }
        return tag;
    }

    private String buildGeneratedEmailSubject(String projectName, String rfiNumber, String subject) {
        // The date inside an email subject is plain text, the same for every reader, so one zone is fixed:
        // India. (The server itself runs in UTC; times shown in the app are converted per viewer.)
        String currentDate = LocalDate.now(SUBJECT_DATE_ZONE).format(SUBJECT_DATE_FORMAT);
        return String.format("%s-%s-%s_%s", cleanProjectName(projectName), rfiNumber, subject, currentDate);
    }

    private static final ZoneId SUBJECT_DATE_ZONE = ZoneId.of("Asia/Kolkata");

    /**
     * N9 / N11: if the text still contains the old generated subject line (project-number-subject_date) with a
     * different number or date, swap it for the real one, so the body never shows a number the subject does not.
     * A body the user wrote without that line is left exactly as written.
     */
    private String renumberBody(String body, String projectName, String subject, String newGeneratedSubject) {
        if (body == null || body.isBlank() || subject == null || subject.isBlank() || newGeneratedSubject == null) {
            return body;
        }
        java.util.regex.Pattern old = java.util.regex.Pattern.compile(
                java.util.regex.Pattern.quote(cleanProjectName(projectName)) + "-i?RFI#\\d+(?:-R\\d+)?-"
                        + java.util.regex.Pattern.quote(subject.trim()) + "_\\d{2}-\\d{2}-\\d{2}",
                java.util.regex.Pattern.CASE_INSENSITIVE);
        return old.matcher(body).replaceAll(java.util.regex.Matcher.quoteReplacement(newGeneratedSubject));
    }

    /**
     * Project name as used in the email subject AND body: a leading "number + dot"
     * is dropped ("20. Project name" -> "Project name"). A number without a dot
     * ("20 Project name") is kept. If nothing would be left, the name is kept as is.
     */
    private String cleanProjectName(String projectName) {
        if (projectName == null) {
            return "";
        }
        String trimmed = projectName.trim();
        String cleaned = LEADING_NUMBER_DOT.matcher(trimmed).replaceFirst("").trim();
        return cleaned.isEmpty() ? trimmed : cleaned;
    }

    private String defaultEmailBody(String projectName, String rfiNumber, String subject) {
        return String.format(EMAIL_BODY_TEMPLATE, buildGeneratedEmailSubject(projectName, rfiNumber, subject));
    }

    /**
     * Creates, stores, and emails an RFI in one step. There is no "draft" state
     * - if the email fails to send, nothing is persisted (the just-stored
     * attachment is deleted too).
     *
     * NO method-level @Transactional (on purpose). The order is:
     *   1. validate (no transaction)
     *   2. lock this project, pick the next RFI number
     *   3. send the email through Gmail            <- no database connection is held
     *   4. save RFI + first email + first history row + project defaults in ONE short transaction
     *      (retried once; if it still fails the log has everything to restore it, and the user is
     *      told NOT to send again)
     *   5. address book + notifications (each in its own transaction, can never undo the send)
     *
     * recipientEmail is user-typed (not read from the project) and, once the
     * send succeeds, is written back onto ProjectStatus.rfiRecipientEmail so
     * the next RFI on this project pre-fills with it.
     */
    @Override
    public Rfi createAndSendRfi(
            String projectName,
            RfiDiscipline discipline,
            RfiTeamType teamType,
            RfiPriority priority,
            String subject,
            String emailBody,
            MultipartFile attachment,
            String senderEmail,
            String senderName,
            String recipientEmail,
            String ccEmails,
            String sentBy,
            Integer startingNumber,
            String ownerUsername,
            boolean draftRoute,
            boolean inAppOnly
    ) throws Exception {

        // "Without mail": the RFI lives only inside the app. Only an INTERNAL RFI can be in-app only -
        // anything that goes to a client must be emailed.
        final boolean inApp = inAppOnly;

        // ── Validation ──────────────────────────────────────────────────
        ProjectStatus project = projectStatusRepository.findByProjectName(projectName)
                .orElseThrow(() -> new ResourceNotFoundException("Project not found: " + projectName));

        if (discipline == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Discipline is required");
        }
        if (teamType == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Team type is required");
        }
        if (inApp && teamType != RfiTeamType.INTERNAL) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "\"Without mail\" is only available for internal RFIs. An RFI to a client is always emailed.");
        }
        if (subject == null || subject.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Subject is required");
        }
        if (attachment == null || attachment.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A PDF attachment is required");
        }
        if (senderEmail == null || !EMAIL_PATTERN.matcher(senderEmail).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid sender email is required");
        }
        if (recipientEmail == null || !EMAIL_PATTERN.matcher(recipientEmail).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid recipient email is required");
        }

        // ── From address must never be a recipient ───────────────────────
        // "From" = the sender's own email AND the Gmail account the mail goes out from.
        // Resolved here (before anything is stored) so a missing Gmail setup fails early.
        // In-app only: no Gmail account is involved at all, so none is required.
        final SenderCredentials creds = inApp ? null : resolveSenderCredentials(sentBy);
        Set<String> fromAddresses = new HashSet<>();
        fromAddresses.add(senderEmail.trim().toLowerCase());
        if (creds != null && creds.fromEmail != null && !creds.fromEmail.isBlank()) {
            fromAddresses.add(creds.fromEmail.trim().toLowerCase());
        }
        String recipientLc = recipientEmail.trim().toLowerCase();
        if (fromAddresses.contains(recipientLc)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Your own (From) address can't be used as the To address");
        }

        // ── Parse + validate CC list ─────────────────────────────────────
        // Comma/semicolon separated, blank entries ignored. Any non-blank
        // entry that isn't a valid address fails loudly (rather than being
        // silently dropped) so a typo in a CC address doesn't quietly send
        // without it. The From address and the To address are never kept in
        // CC (an address is either To or CC, not both).
        List<String> ccList = new ArrayList<>();
        if (ccEmails != null && !ccEmails.isBlank()) {
            for (String raw : ccEmails.split("[,;]")) {
                String trimmed = raw.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (!EMAIL_PATTERN.matcher(trimmed).matches()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "\"" + trimmed + "\" is not a valid CC email address");
                }
                String trimmedLc = trimmed.toLowerCase();
                if (fromAddresses.contains(trimmedLc) || trimmedLc.equals(recipientLc)) {
                    continue;
                }
                if (!ccList.contains(trimmed)) {
                    ccList.add(trimmed);
                }
            }
        }
        String normalizedCcEmails = ccList.isEmpty() ? null : String.join(", ", ccList);

        // Employees set to "No access" / "View only" for RFI can never act on an RFI, so they
        // may not be on To or CC. Checked before anything is stored or sent.
        rfiAccessService.requireFullRfiAccessForRecipients(recipientEmail, ccList);

        String originalName = attachment.getOriginalFilename();
        boolean looksLikePdf
                = MediaType.APPLICATION_PDF_VALUE.equalsIgnoreCase(attachment.getContentType())
                && originalName != null
                && originalName.toLowerCase().endsWith(".pdf");
        if (!looksLikePdf) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only PDF files are accepted");
        }
        requirePdfContent(attachment);
        if (attachment.getSize() > maxAttachmentBytes) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "The PDF is too large (maximum " + (maxAttachmentBytes / (1024 * 1024))
                            + " MB). Please compress it and try again.");
        }

        if (inApp && attachment.getSize() > inAppMaxAttachmentBytes) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "The PDF is too large for an in-app RFI (maximum " + (inAppMaxAttachmentBytes / (1024 * 1024))
                            + " MB, because the file is kept in the database). Compress it, or choose \"With mail\".");
        }

        validateStartingNumber(startingNumber);

        // ── Internal workflow people ─────────────────────────────────────
        // INTERNAL: the To address is the Checker (must be an employee), and an Owner is picked
        // now so the approval later can never fail for lack of one.
        final String checkerUsername;
        final String resolvedOwner;
        // An Owner who sends an INTERNAL RFI is not a Drafter: the person it is sent to is NOT a Checker
        // and there is no review workflow. It is a plain internal RFI with the normal status actions.
        final boolean ownerSender = teamType == RfiTeamType.INTERNAL && sentBy != null
                && userRepository.findByUsername(sentBy.trim())
                        .map(u -> "OWNER".equalsIgnoreCase(u.getRole() == null ? null : u.getRole().trim()))
                        .orElse(false);
        final boolean workflow = teamType == RfiTeamType.INTERNAL && !ownerSender;
        // An in-app RFI is seen only inside the app, so every address on it must belong to an employee.
        if (inApp) {
            requireEmployeeRecipients(recipientEmail, ccList);
        }
        if (workflow) {
            checkerUsername = userRepository.findFirstByEmailIgnoreCase(recipientEmail.trim())
                    .map(User::getUsername)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "An internal RFI goes to a Checker, who must be an employee. "
                                    + "No employee has the email " + recipientEmail.trim()));
            resolvedOwner = resolveOwner(ownerUsername);
            // The draft route (recipient makes a draft and sends it straight to the Owner) is only for an
            // internal RFI that is sent to an Owner. For anyone else it is Check & approve only.
            if (draftRoute) {
                final boolean recipientIsOwner = userRepository.findByUsername(checkerUsername)
                        .map(u -> "OWNER".equalsIgnoreCase(u.getRole() == null ? null : u.getRole().trim()))
                        .orElse(false);
                if (!recipientIsOwner) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "The draft route is only available when the RFI is sent to an Owner. "
                                    + "Anyone else checks and approves it.");
                }
            }
        } else {
            checkerUsername = null;
            resolvedOwner = null;
        }

        // ── Reserve the number in a split second, then send with NO project lock held ───────
        // FIX: before, the whole project was locked while Gmail was sending (up to 90 s), so one slow
        // send blocked every other RFI of that project. Now only the number is reserved (see
        // RfiNumberReservations); the slow email goes out while other people keep creating RFIs.
        final String rfiNumber = reserveNextRfiNumber(projectName, startingNumber, teamType);
        // true = the email is already out, so the number must stay used even if saving fails
        final boolean[] keepNumber = {false};

        final Rfi saved;
        try {
            // ── Email subject/body ─────────────────────────────────────────
            // If an earlier RFI of this project (e.g. the cancelled iRFI#005-C) already used this exact
            // subject, a tag is added after the number ("...iRFI#005-R2-...") so Gmail searches by subject
            // can never match two different RFIs.
            final String subjectNumber = subjectNumberFor(projectName, rfiNumber, subject);
            final String generatedEmailSubject = buildGeneratedEmailSubject(projectName, subjectNumber, subject);
            // N9: the preview number is not reserved. If someone created an RFI between the preview and the send, the
            // subject got the real number; the edited body is brought in line (only its generated subject line).
            final String resolvedEmailBody = (emailBody == null || emailBody.isBlank())
                    ? defaultEmailBody(projectName, subjectNumber, subject)
                    : renumberBody(emailBody, projectName, subject, generatedEmailSubject);
            log.info("RFI email body for {}: {} (length {})",
                    generatedEmailSubject,
                    (emailBody == null || emailBody.isBlank()) ? "using generated default" : "using caller-supplied override",
                    resolvedEmailBody.length());

            final Attachment savedAttachment;
            final GmailSendResult sendResult;
            if (inApp) {
                // ── In-app only: nothing is emailed. The file IS kept in the database (no Gmail copy exists). ──
                savedAttachment = fileStorageService.storeBytes(
                        attachment.getBytes(), originalName, attachment.getContentType(), sentBy);
                sendResult = null;
            } else {
                // ── Record the file (WITHOUT copying its bytes into the database) ───
                savedAttachment = fileStorageService.storePlaceholder(attachment, sentBy);

                // ── Send the email (NO transaction open); on failure, undo the stored file ──
                try {
                    log.info("sendWithAttachment ccList=[{}]", ccList);
                    sendResult = emailService.sendWithAttachment(
                            recipientEmail,
                            generatedEmailSubject,
                            resolvedEmailBody,
                            attachment.getBytes(),
                            originalName,
                            attachment.getContentType(),
                            senderEmail,
                            ccList,
                            creds.refreshToken,
                            creds.fromEmail,
                            senderName,
                            creds.clientId,
                            creds.clientSecret
                    );
                } catch (Exception e) {
                    attachmentRepository.delete(savedAttachment);
                    throw RfiErrors.build(HttpStatus.BAD_GATEWAY, "Failed to send the RFI email", e);
                }
                keepNumber[0] = true;   // the email is out: this number is now used, whatever happens next

                // ── The email is out: point the attachment at its copy in the Gmail thread ──
                // (never throws; falls back to keeping the bytes in the database if Gmail can't be read)
                gmailAttachmentService.linkSentAttachments(
                        List.of(savedAttachment), List.of(attachment), sendResult.getMessageId(),
                        sentBy, creds.refreshToken, creds.clientId, creds.clientSecret);
            }
            final String sentThreadId = sendResult == null ? null : sendResult.getThreadId();
            final String sentMessageId = sendResult == null ? null : sendResult.getMessageId();

            // ── Persist only after the email has actually gone out, in ONE short transaction ──
            final String storedBody = EmailBodyCleaner.cap(resolvedEmailBody, storedBodyMaxChars);
            final String sentByTrimmed = sentBy == null ? null : sentBy.trim();   // stored trimmed -> index-friendly
            final String ccToStore = normalizedCcEmails;
            final Supplier<Rfi> persist = () -> tx().<Rfi>execute(status -> {
                Rfi rfi = new Rfi();
                rfi.setProjectName(projectName);
                rfi.setRfiNumber(rfiNumber);
                rfi.setDiscipline(discipline);
                rfi.setTeamType(teamType);
                // Null (client sent nothing) -> MEDIUM. Invalid values were already rejected as 400 upstream.
                rfi.setPriority(priority != null ? priority : RfiPriority.DEFAULT);
                rfi.setSubject(subject);
                rfi.setGeneratedEmailSubject(generatedEmailSubject);
                rfi.setEmailBody(storedBody);
                rfi.setRecipientEmail(recipientEmail);
                rfi.setCcEmails(ccToStore);
                rfi.setSenderEmail(senderEmail);
                rfi.setSenderName(senderName);
                rfi.setAttachment(savedAttachment);
                rfi.setStatus(RfiStatus.OPEN);
                rfi.setSentBy(sentByTrimmed);
                rfi.setInAppOnly(inApp);
                if (workflow) {
                    rfi.setCheckerUsername(checkerUsername);
                    rfi.setOwnerUsername(resolvedOwner);
                    rfi.setInternalStage(RfiInternalStage.CHECKER_REVIEW);
                    rfi.setDraftRoute(draftRoute);
                    if (draftRoute) {
                        // Sent to an Owner as a DRAFT: no Checker step. The Owner edits it and sends it to
                        // the client.
                        // N11: while it is still an iRFI the text carries the iRFI number, like the record. The
                        // number becomes RFI#nnn in subject and body at the moment the Owner sends it (see doDispatchDraft).
                        rfi.setOwnerUsername(checkerUsername);
                        rfi.setGeneratedEmailSubject(generatedEmailSubject);
                        rfi.setEmailBody(defaultEmailBody(projectName, subjectNumber, subject));
                        rfi.setInternalStage(RfiInternalStage.DRAFT_OWNER);
                        rfi.setStatus(RfiStatus.DRAFTING);
                        rfi.setDirectToOwnerBy(sentByTrimmed);
                        rfi.setDirectToOwnerAt(LocalDateTime.now());
                    }
                }
                rfi.setCreatedAt(LocalDateTime.now());
                rfi.setGmailThreadId(sentThreadId);   // null when in-app only: there is no Gmail thread
                Rfi savedRfi = rfiRepository.saveAndFlush(rfi);

                RfiEmailMessage outgoing = new RfiEmailMessage();
                outgoing.setRfi(savedRfi);
                outgoing.setDirection(RfiEmailDirection.OUTGOING);
                outgoing.setGmailMessageId(sentMessageId);
                outgoing.setGmailThreadId(sentThreadId);
                outgoing.setFromAddress(senderEmail);
                outgoing.setToAddress(recipientEmail);
                outgoing.setCcAddress(ccToStore);
                outgoing.setSubject(generatedEmailSubject);
                outgoing.setBodyText(storedBody);
                // The preview snippet only duplicates the body; in-app messages skip it to save space.
                if (!inApp) {
                    outgoing.setSnippet(storedBody.length() > 200 ? storedBody.substring(0, 200) : storedBody);
                }
                outgoing.setMessageDate(LocalDateTime.now());
                outgoing.getAttachments().add(savedAttachment);
                rfiEmailMessageRepository.save(outgoing);

                // ── Seed the status history ─────────────────────────────────
                RfiStatusHistory created = new RfiStatusHistory();
                created.setRfi(savedRfi);
                created.setOldStatus(null);
                created.setNewStatus(RfiStatus.OPEN);
                created.setChangedBy(sentByTrimmed);
                created.setNote(inApp
                        ? "RFI created and sent in-app (no email) to " + recipientEmail
                        : "RFI created and issued to " + recipientEmail);
                rfiStatusHistoryRepository.save(created);
                if (draftRoute && workflow) {
                    RfiStatusHistory drafted = new RfiStatusHistory();
                    drafted.setRfi(savedRfi);
                    drafted.setOldStatus(RfiStatus.OPEN);
                    drafted.setNewStatus(RfiStatus.DRAFTING);
                    drafted.setChangedBy(sentByTrimmed);
                    drafted.setNote("Sent to the Owner (" + checkerUsername + ") as a draft by " + sentByTrimmed
                            + ", without Checker review");
                    rfiStatusHistoryRepository.save(drafted);
                }

                // ── Save the typed recipient + CC list back onto the project for reuse ──
                // (in-app RFIs go to colleagues, not to the client, so the client defaults stay untouched)
                // Only an EXTERNAL RFI goes to the client. An internal RFI sent "With mail" goes to a
                // colleague (the Checker), so it must not replace the project's saved client To / CC.
                if (!inApp && teamType == RfiTeamType.EXTERNAL) {
                    ProjectStatus projectRow = projectStatusRepository.findByProjectName(projectName)
                            .orElseThrow(() -> new ResourceNotFoundException("Project not found: " + projectName));
                    projectRow.setRfiRecipientEmail(recipientEmail);
                    projectRow.setRfiCcEmails(ccToStore);
                    projectStatusRepository.save(projectRow);
                }

                // A new RFI should show up on any client page that lists this project's RFIs.
                publicRfiShareService.evictProjectAfterCommit(projectName);
                return savedRfi;
            });
            if (inApp) {
                // No email went out, so nothing can be duplicated by a retry: save once and, on failure,
                // remove the file again so no orphan bytes stay in the database.
                try {
                    saved = persist.get();
                } catch (RuntimeException e) {
                    try {
                        attachmentRepository.delete(savedAttachment);
                    } catch (RuntimeException ignored) {
                        // best-effort clean-up; the original error is what matters
                    }
                    throw e;
                }
            } else {
                // If the save keeps failing after the email went out, the user still gets "sent" (a placeholder) and the
                // save continues in the background; the number stays reserved until it really is saved.
                final Supplier<Rfi> placeholder = () -> {
                    Rfi p = new Rfi();
                    p.setProjectName(projectName);
                    p.setRfiNumber(rfiNumber);
                    p.setDiscipline(discipline);
                    p.setTeamType(teamType);
                    p.setSubject(subject);
                    p.setGeneratedEmailSubject(generatedEmailSubject);
                    p.setRecipientEmail(recipientEmail);
                    p.setCcEmails(ccToStore);
                    p.setSenderEmail(senderEmail);
                    p.setSenderName(senderName);
                    p.setAttachment(savedAttachment);
                    p.setStatus(draftRoute && workflow ? RfiStatus.DRAFTING : RfiStatus.OPEN);
                    p.setSentBy(sentByTrimmed);
                    p.setCreatedAt(LocalDateTime.now());
                    p.setGmailThreadId(sentThreadId);
                    return p;
                };
                saved = this.<Rfi>persistAfterSend("RFI " + rfiNumber, sendResult, persist, placeholder,
                        () -> rfiNumberReservations.release(projectName, reservationKey(rfiNumber)));
            }
            // saved: the RFI row itself now holds the number. A placeholder (no id) means the save is still pending,
            // so the reservation must stay until the background save is done.
            keepNumber[0] = saved.getId() == null && !inApp;
        } finally {
            // Email failed or nothing was saved -> hand the number back (no gap). If the email went out but
            // saving failed, the number stays reserved so nobody can reuse it.
            if (!keepNumber[0]) {
                rfiNumberReservations.release(projectName, reservationKey(rfiNumber));
            }
        }

        // ── Post-send extras (address book + notifications) ──────────────
        // Run only AFTER the RFI is safely committed, each in its own transaction, so a failure
        // here can never roll back or fail a send that has already gone out.
        final Long senderUserId = creds == null ? null : creds.userId;
        final String fromLabel = (senderName != null ? senderName : sentBy);

        final List<String> toList = new ArrayList<>(RfiAccessService.parseEmails(recipientEmail));
        final Set<String> toLower = new HashSet<>(toList);
        final List<String> ccOnlyList = new ArrayList<>();
        for (String cc : ccList) {
            String normalized = RfiAccessService.normalizeEmail(cc);
            if (normalized == null || !toLower.contains(normalized)) {
                ccOnlyList.add(cc);
            }
        }

        try {
            // The address book is for Gmail recipients; an in-app RFI to colleagues does not touch it.
            if (!inApp) {
                rfiSettingsService.recordContactUsage(senderUserId, RfiEmailAddressType.TO, recipientEmail);
                for (String cc : ccList) {
                    rfiSettingsService.recordContactUsage(senderUserId, RfiEmailAddressType.CC, cc);
                }
            }
        } catch (Exception e) {
            log.warn("Failed to record TO/CC address(es) for RFI {}: {}", rfiNumber, e.getMessage());
        }
        try {
            rfiCcNotificationService.notifyCcEmployees(
                    toList,
                    sentBy,
                    "New RFI " + rfiNumber,
                    "You received RFI " + rfiNumber + " (" + projectName + "): \"" + subject
                            + "\", sent by " + fromLabel + "."
            );
            rfiCcNotificationService.notifyCcEmployees(
                    ccOnlyList,
                    sentBy,
                    "New RFI " + rfiNumber,
                    "You were CC'd on RFI " + rfiNumber + " (" + projectName + "): \"" + subject
                            + "\", sent to " + recipientEmail + " by " + fromLabel + "."
            );
        } catch (Exception e) {
            log.warn("Failed to send notifications for RFI {}: {}", rfiNumber, e.getMessage());
        }

        return saved;
    }

    // ═════════════════════════════════════════════════════════════════════
    //  OLD RFI: add an RFI that was created before the project used this app
    // ═════════════════════════════════════════════════════════════════════

    /** The statuses an old RFI can be added with. Cancelled / draft / internal-workflow statuses make no sense here. */
    private static final Set<RfiStatus> OLD_RFI_STATUSES = java.util.EnumSet.of(
            RfiStatus.OPEN, RfiStatus.RESPONSE_RECEIVED, RfiStatus.PARTIALLY_ANSWERED, RfiStatus.UNDER_REVIEW,
            RfiStatus.OUTSTANDING, RfiStatus.RESUBMITTED, RfiStatus.REOPENED, RfiStatus.CLOSED);

    /**
     * Adds an OLD RFI: only its number, its LATEST status, its latest attachment and its subject - never its
     * history. It is an INTERNAL RFI ("iRFI#007") flagged {@code legacyRfi}.
     *
     * Nothing is ever emailed by the app for it, and it has NO status buttons (reply / resubmit / reopen / close /
     * outstanding ... are all refused, see requireNotOldRfi). Its status moves only when the person adds emails to
     * it from the Inbox: the existing "add from Inbox" path stores the mail and changes the status by who wrote it.
     * It is not in-app only, so the Inbox accepts it.
     *
     * The number the user gives is kept exactly. The next new RFI of the project continues after the highest
     * number (see nextRfiNumber).
     */
    @Override
    public Rfi importOldRfi(
            String projectName,
            RfiDiscipline discipline,
            RfiPriority priority,
            String subject,
            Integer oldNumber,
            RfiStatus latestStatus,
            String statusNote,
            MultipartFile attachment,
            String senderEmail,
            String senderName,
            String sentBy
    ) throws Exception {
        // ── Validation (nothing is stored before every check has passed) ───────────────
        projectStatusRepository.findByProjectName(projectName)
                .orElseThrow(() -> new ResourceNotFoundException("Project not found: " + projectName));
        if (discipline == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Discipline is required");
        }
        if (subject == null || subject.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Subject is required");
        }
        final String cleanSubject = subject.trim();
        if (cleanSubject.length() > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Subject must be 200 characters or fewer");
        }
        if (oldNumber == null || oldNumber < 1 || oldNumber > MAX_STARTING_RFI_NUMBER) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The old RFI number must be between 1 and " + MAX_STARTING_RFI_NUMBER);
        }
        if (latestStatus == null || !OLD_RFI_STATUSES.contains(latestStatus)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Choose the latest status of the old RFI (Open, Response received, Partially answered, "
                            + "Under review, Outstanding, Resubmitted, Reopened or Closed)");
        }
        final String note = statusNote == null ? "" : statusNote.trim();
        if (note.length() > 1000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The status note must be 1000 characters or fewer");
        }
        if (attachment == null || attachment.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The latest PDF of the old RFI is required");
        }
        validatePdf(attachment);
        // The old RFI's PDF is kept in the database (there is no Gmail copy), so the small in-app limit applies.
        if (attachment.getSize() > inAppMaxAttachmentBytes) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "The PDF is too large for an old RFI (maximum " + (inAppMaxAttachmentBytes / (1024 * 1024))
                            + " MB, because the file is kept in the database). Please compress it and try again.");
        }
        if (senderEmail == null || !EMAIL_PATTERN.matcher(senderEmail).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid sender email is required");
        }

        // ── Reserve the old number (refuses a number the project already has) ─────────
        final String rfiNumber = reserveOldRfiNumber(projectName, oldNumber);

        final String originalName = attachment.getOriginalFilename();
        Attachment savedAttachment = null;
        final Rfi saved;
        try {
            final String subjectNumber = subjectNumberFor(projectName, rfiNumber, cleanSubject);
            final String generatedEmailSubject = buildGeneratedEmailSubject(projectName, subjectNumber, cleanSubject);
            final String statusLabel = latestStatus.name().replace('_', ' ').toLowerCase();
            final String bodyText = "Old RFI added to the app (it was created before this project used the app).\n"
                    + "Latest status: " + statusLabel + "."
                    + (note.isEmpty() ? "" : "\nNote: " + note);

            // The file's bytes are kept in the database: no email was sent, so no Gmail copy exists.
            savedAttachment = fileStorageService.storeBytes(
                    attachment.getBytes(), originalName, attachment.getContentType(), sentBy);
            final Attachment fileRecord = savedAttachment;
            final String sentByTrimmed = sentBy == null ? null : sentBy.trim();
            final String storedBody = EmailBodyCleaner.cap(bodyText, storedBodyMaxChars);

            saved = tx().<Rfi>execute(status -> {
                Rfi rfi = new Rfi();
                rfi.setProjectName(projectName);
                rfi.setRfiNumber(rfiNumber);
                rfi.setDiscipline(discipline);
                rfi.setTeamType(RfiTeamType.INTERNAL);            // an old RFI is always internal ("iRFI#nnn")
                rfi.setInternalStage(null);                        // ...but it is NOT in the Checker / Owner workflow
                rfi.setPriority(priority != null ? priority : RfiPriority.DEFAULT);
                rfi.setSubject(cleanSubject);
                rfi.setGeneratedEmailSubject(generatedEmailSubject);
                rfi.setEmailBody(storedBody);
                rfi.setRecipientEmail("");                         // no To / CC: nothing is ever sent, mail is added from the Inbox
                rfi.setCcEmails(null);
                rfi.setSenderEmail(senderEmail);
                rfi.setSenderName(senderName);
                rfi.setAttachment(fileRecord);
                rfi.setStatus(latestStatus);
                rfi.setSentBy(sentByTrimmed);
                rfi.setInAppOnly(false);                           // false so the Inbox can add emails to it
                rfi.setLegacyRfi(true);
                rfi.setCreatedAt(LocalDateTime.now());
                rfi.setGmailThreadId(null);                        // no thread: nothing is ever sent by the app
                Rfi savedRfi = rfiRepository.saveAndFlush(rfi);

                // One line on the timeline carrying the latest PDF, so the file is visible and downloadable.
                RfiEmailMessage record = new RfiEmailMessage();
                record.setRfi(savedRfi);
                record.setDirection(RfiEmailDirection.OUTGOING);
                record.setFromAddress(senderEmail);
                record.setToAddress("");
                record.setCcAddress(null);
                record.setSubject(generatedEmailSubject);
                record.setBodyText(storedBody);
                record.setMessageDate(LocalDateTime.now());
                record.getAttachments().add(fileRecord);
                rfiEmailMessageRepository.save(record);

                RfiStatusHistory created = new RfiStatusHistory();
                created.setRfi(savedRfi);
                created.setOldStatus(null);
                created.setNewStatus(latestStatus);
                created.setChangedBy(sentByTrimmed);
                created.setNote("Old RFI added with latest status " + statusLabel
                        + ". From now on its status follows the emails added from the Inbox."
                        + (note.isEmpty() ? "" : " " + note));
                rfiStatusHistoryRepository.save(created);

                publicRfiShareService.evictProjectAfterCommit(projectName);
                return savedRfi;
            });
        } catch (RuntimeException e) {
            if (savedAttachment != null) {
                try {
                    attachmentRepository.delete(savedAttachment);
                } catch (RuntimeException ignored) {
                    // best-effort clean-up; the original error is what matters
                }
            }
            // The database refused the row as a duplicate ("Duplicate entry ..."): say it in plain words instead of
            // a generic "Failed to add the old RFI".
            if (isDuplicateKey(e)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "RFI number " + oldNumber + " already exists in this project. "
                                + "Each number can be used only once, so enter a different number. "
                                + "To update the existing one, open it and use Add from Inbox.");
            }
            throw e;
        } finally {
            // The RFI row now holds the number (or nothing was saved): the parking spot is no longer needed.
            rfiNumberReservations.release(projectName, reservationKey(rfiNumber));
        }

        return saved;
    }

    /** True when the error (or one of its causes) is the database's "Duplicate entry" / unique-key refusal. */
    private static boolean isDuplicateKey(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof org.springframework.dao.DuplicateKeyException) {
                return true;
            }
            String m = c.getMessage();
            if (m != null && (m.contains("Duplicate entry") || m.contains("duplicate key"))) {
                return true;
            }
            if (c.getCause() == c) {
                break;
            }
        }
        return false;
    }

    /**
     * Takes exactly the number the user gave ("iRFI#007": an old RFI is internal). 409 when the project already uses it (a live RFI or one
     * that is being created right now). Same lock + reservation table as normal numbering, so two people adding
     * the same old number at the same time can never both succeed.
     */
    private String reserveOldRfiNumber(String projectName, int oldNumber) {
        final String number = String.format("%s%03d", INTERNAL_NUMBER_PREFIX, oldNumber);
        final ReentrantLock lock = lockFor(projectName);
        boolean locked;
        try {
            locked = lock.tryLock(PROJECT_LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            java.lang.Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The request was interrupted. Please try again.");
        }
        if (!locked) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The server is busy numbering RFIs for this project. Please try again in a moment.");
        }
        try {
            for (String n : liveNumbers(projectName)) {
                if (numberValue(n) == oldNumber) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "RFI number " + oldNumber + " already exists in this project as " + n + ". "
                                    + "Each number can be used only once, so enter a different number. "
                                    + "To update the existing one, open " + n + " and use Add from Inbox.");
                }
            }
            if (!rfiNumberReservations.tryReserve(projectName, reservationKey(number))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "RFI number " + oldNumber + " is being added by someone else right now. "
                                + "Wait a moment, check the RFI list, then try again with a different number if it now exists.");
            }
            return number;
        } finally {
            lock.unlock();
        }
    }

    /**
     * User-controlled status transition. Always logged to RfiStatusHistory.
     * This is the ONLY way an RFI is manually closed/reopened/etc — the
     * Gmail sync job (RfiGmailSyncService) only ever moves a non-terminal
     * RFI to RESPONSE_RECEIVED, and never touches CLOSED/CANCELLED RFIs.
     */
    @Override
    @Transactional
    public Rfi updateStatus(Long rfiId, RfiStatus newStatus, String note, String changedBy) {
        return updateStatus(rfiId, newStatus, note, changedBy, false);
    }

    @Override
    @Transactional
    public Rfi updateStatus(Long rfiId, RfiStatus newStatus, String note, String changedBy, boolean viaInbox) {
        return updateStatus(rfiId, newStatus, note, changedBy, viaInbox, null);
    }

    @Override
    @Transactional
    public Rfi updateStatus(Long rfiId, RfiStatus newStatus, String note, String changedBy, boolean viaInbox,
                            List<String> emailIds) {
        if (newStatus == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A target status is required");
        }

        if (rfiId == null || rfiId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Valid RFI ID is required");
        }
        // Row lock (see RfiRepository#findByIdForUpdate): a reply arriving by email or another
        // person's change can no longer be overwritten by this one (or the other way round).
        Rfi rfi = rfiRepository.findByIdForUpdate(rfiId)
                .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));
        if (!viaInbox) {
            requireNotOldRfi(rfi);   // an old RFI's status moves only through the Inbox dialog
        }

        // The two workflow-only statuses can be reached ONLY through approve / generate-draft,
        // never by a plain status call (that would skip the Checker or the Owner).
        if (newStatus == RfiStatus.INTERNAL_APPROVED || newStatus == RfiStatus.DRAFTING) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    newStatus + " can only be set by the internal approval workflow");
        }
        // Approved by the Checker and waiting for the Owner: only cancelling is possible until it is sent.
        if (rfi.getTeamType() == RfiTeamType.INTERNAL && rfi.getInternalStage() == RfiInternalStage.DRAFT_OWNER
                && newStatus != RfiStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This iRFI was approved by the Checker and is waiting for the Owner to send it to the client. "
                            + "Until then it can only be cancelled.");
        }
        // Older workflow: once approved, the internal RFI is finished and its generated draft carries on.
        if (rfi.getStatus() == RfiStatus.INTERNAL_APPROVED && rfi.getForwardedRfiId() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This internal RFI was approved and forwarded; continue on the external RFI "
                            + "(id " + rfi.getForwardedRfiId() + ")");
        }
        // A draft that was not sent yet can only be cancelled (or sent via dispatch).
        if (rfi.getStatus() == RfiStatus.DRAFTING && newStatus != RfiStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This RFI is still a draft. Edit it and send it to the client, or cancel it.");
        }

        // FIX: Closed / Cancelled are locked ON THE SERVER, not only on the screen.
        //   CANCELLED -> final, no status change at all.
        //   CLOSED    -> may only be Cancelled; to continue it, use "Reopen" (which needs a message).
        if (rfi.getStatus() == RfiStatus.CANCELLED && newStatus != RfiStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " is Cancelled and cannot be changed.");
        }
        if (rfi.getStatus() == RfiStatus.CLOSED
                && newStatus != RfiStatus.CLOSED && newStatus != RfiStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " is Closed. Use Reopen to continue it.");
        }

        // Only people on the To/CC list may change the status (403 for everyone else).
        RfiParticipantRole role = rfiAccessService.requireParticipant(rfi, changedBy);

        // A cancelled INTERNAL RFI that never reached the client gives its number back as "iRFI#005-C",
        // so the next RFI can continue from that number (no gap in what the client sees).
        if (newStatus == RfiStatus.CANCELLED && rfi.getStatus() != RfiStatus.CANCELLED) {
            markInternalNumberCancelled(rfi);
        }

        // From the "add emails from the Inbox" dialog the status follows the newest email of the RFI, so its history row
        // is stamped with that email's date (not with "now"): on the timeline it sits right after the email it came
        // from, instead of at the very end after emails that are newer than the time it was linked.
        java.time.LocalDateTime occurredAt = null;
        if (viaInbox) {
            // The emails added together with THIS status (their newest date) so "email 1 + status 1" stay together and
            // "email 2 + status 2" come after, whatever order the emails were added in. Without ids: the newest email.
            if (emailIds != null && !emailIds.isEmpty()) {
                occurredAt = rfiEmailMessageRepository.findByRfiIdAndGmailMessageIdIn(rfiId, emailIds).stream()
                        .map(RfiEmailMessage::getMessageDate)
                        .filter(java.util.Objects::nonNull)
                        .max(java.util.Comparator.naturalOrder())
                        .orElse(null);
            }
            if (occurredAt == null) {
                occurredAt = rfiEmailMessageRepository.findFirstByRfiIdOrderByMessageDateDesc(rfiId)
                        .map(RfiEmailMessage::getMessageDate)
                        .orElse(null);
            }
        }

        // Status + history + notifications all happen in the one shared place.
        return rfiStatusTransitionService.transition(
                rfi, newStatus, changedBy, role, RfiActionSource.APP, note, false, null, occurredAt);
    }

    /**
     * An OLD RFI (added with "Add old RFI") has no status buttons: its status moves ONLY when emails are added to it
     * from the Inbox (see RfiInboxLinkService / RfiGmailSyncService). Every app-side status change refuses it here.
     */
    private static void requireNotOldRfi(Rfi rfi) {
        if (rfi.isLegacyRfi()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " is an old RFI: its status cannot be changed here. "
                            + "Add the emails from your Inbox and the status follows them.");
        }
    }

    private static final String CANCELLED_SUFFIX = "-C";

    /** True for a number already marked cancelled, e.g. "iRFI#005-C" or "iRFI#005-C2". */
    private static boolean isCancelledNumber(String number) {
        return number != null && number.matches(".*-C\\d*$");
    }

    /**
     * Renames a never-sent internal RFI ("iRFI#005") to "iRFI#005-C" (or "-C2", "-C3" when that is taken).
     * Only the number changes; the email subject / Gmail thread are untouched, so sync keeps working.
     */
    private void markInternalNumberCancelled(Rfi rfi) {
        final String number = rfi.getRfiNumber();
        if (rfi.getTeamType() != RfiTeamType.INTERNAL
                || rfi.getTransitionedAt() != null
                || rfi.getInternalRfiNumber() != null
                || rfi.getSourceRfiId() != null
                || number == null || !number.startsWith(INTERNAL_NUMBER_PREFIX)
                || isCancelledNumber(number)) {
            return;
        }
        Set<String> taken = new HashSet<>(rfiRepository.findRfiNumbersByProjectName(rfi.getProjectName()));
        String candidate = number + CANCELLED_SUFFIX;
        for (int i = 2; taken.contains(candidate); i++) {
            candidate = number + CANCELLED_SUFFIX + i;
        }
        rfi.setRfiNumber(candidate);
    }

    /**
     * Builds the chronological (oldest-first) timeline the frontend renders:
     * RFI Created -> Email Sent -> Response Received -> ... -> Status Changed.
     */
    @Override
    public List<RfiTimelineEventDto> getRfiHistory(Long rfiId) {
        return getRfiHistory(rfiId, null);
    }

    @Override
    public List<RfiTimelineEventDto> getRfiHistory(Long rfiId, String viewerUsername) {
        return getRfiHistory(getRfiById(rfiId), viewerUsername);
    }

    /** Same timeline for an RFI the caller has ALREADY loaded (the combined "detail" call: no second read of the RFI). */
    @Override
    public List<RfiTimelineEventDto> getRfiHistory(Rfi rfi, String viewerUsername) {
        final Long rfiId = rfi.getId();

        // Did the person looking at this RFI RECEIVE it (To/CC, not the sender)?
        // If so, the first email in the thread (the RFI itself) is "RFI Received"
        // for them, not "Email Sent".
        boolean viewerReceivedIt = viewerUsername != null
                && rfiAccessService.isReceivedBy(rfi, viewerUsername);
        boolean firstOutgoingMarked = false;

        List<RfiTimelineEventDto> events = new ArrayList<>();

        final List<RfiEmailMessage> emails = rfiEmailMessageRepository.findByRfiIdOrderByMessageDateAsc(rfiId);
        // An iRFI that was sent to the client keeps its whole internal history. Its "created" row
        // describes the INTERNAL beginning (Drafter, iRFI number, first internal email); the
        // hand-over to the client is the PROCESS_TRANSITION marker added below.
        final boolean converted = rfi.getTransitionedAt() != null;
        // For an RFI in the internal workflow (waiting for the Checker / Owner, or already converted)
        // the "created" row must describe the ORIGINAL internal email, not the rewritten text the
        // Owner is about to send to the client.
        final boolean internalJourney = converted || rfi.getInternalStage() != null;
        final RfiEmailMessage firstEmail = (internalJourney && !emails.isEmpty()) ? emails.get(0) : null;

        RfiTimelineEventDto createdEvent = new RfiTimelineEventDto();
        createdEvent.setType("RFI_CREATED");
        createdEvent.setTimestamp(rfi.getCreatedAt());
        createdEvent.setSender(firstEmail != null ? firstEmail.getFromAddress() : rfi.getSenderEmail());
        createdEvent.setRecipient(firstEmail != null ? firstEmail.getToAddress() : rfi.getRecipientEmail());
        createdEvent.setCc(firstEmail != null ? firstEmail.getCcAddress() : rfi.getCcEmails());
        createdEvent.setSubject(firstEmail != null ? firstEmail.getSubject() : rfi.getGeneratedEmailSubject());
        if (converted) {
            String creator = rfi.getDraftedBy() != null ? rfi.getDraftedBy() : rfi.getSentBy();
            String internalNumber = rfi.getInternalRfiNumber() != null ? rfi.getInternalRfiNumber() : rfi.getRfiNumber();
            createdEvent.setMessage(internalNumber + " created by " + creator);
            createdEvent.setPerformedBy(creator);
        } else {
            createdEvent.setMessage(rfi.isLegacyRfi()
                    ? "Old RFI " + rfi.getRfiNumber() + " added by " + rfi.getSentBy()
                            + ". Its earlier history is not in the app: only the latest status, subject and attachment were entered."
                    : "RFI " + rfi.getRfiNumber() + " created by " + rfi.getSentBy());
            createdEvent.setPerformedBy(rfi.getSentBy());
        }
        events.add(createdEvent);

        if (converted) {
            RfiTimelineEventDto marker = new RfiTimelineEventDto();
            marker.setType("PROCESS_TRANSITION");
            marker.setTimestamp(rfi.getTransitionedAt());
            marker.setSubject("Transitioned to External");
            marker.setPerformedBy(rfi.getTransitionedBy());
            final String was = rfi.getInternalRfiNumber() != null ? rfi.getInternalRfiNumber() : "The iRFI";
            marker.setMessage(rfi.getDirectToOwnerBy() != null
                    ? was + " was sent as a draft to the Owner by " + rfi.getDirectToOwnerBy()
                            + " (no Checker review), then sent by " + rfi.getTransitionedBy()
                            + " and transitioned to External Process. It is now " + rfi.getRfiNumber() + "."
                    : was + " approved by " + rfi.getTransitionedBy()
                            + " and transitioned to External Process. It is now " + rfi.getRfiNumber() + ".");
            events.add(marker);
        }

        for (RfiEmailMessage email : emails) {
            RfiTimelineEventDto event = new RfiTimelineEventDto();
            event.setType(email.getDirection() == RfiEmailDirection.OUTGOING ? "EMAIL_SENT" : "REPLY_RECEIVED");
            if (viewerReceivedIt && !firstOutgoingMarked && email.getDirection() == RfiEmailDirection.OUTGOING) {
                event.setReceivedByViewer(true);
                firstOutgoingMarked = true;
            }
            event.setTimestamp(email.getMessageDate());
            event.setSender(email.getFromAddress());
            event.setRecipient(email.getToAddress());
            event.setCc(email.getCcAddress());
            event.setSubject(email.getSubject());
            event.setMessage(email.getBodyText() != null ? email.getBodyText() : email.getSnippet());
            event.setAttachments(email.getAttachments());
            event.setGmailMessageId(email.getGmailMessageId());
            event.setGmailThreadId(email.getGmailThreadId());
            events.add(event);
        }

        for (RfiStatusHistory history : rfiStatusHistoryRepository.findByRfiIdOrderByChangedAtAsc(rfiId)) {
            RfiTimelineEventDto event = new RfiTimelineEventDto();
            event.setType("STATUS_CHANGED");
            event.setTimestamp(history.getChangedAt());
            event.setFromStatus(history.getOldStatus());
            event.setToStatus(history.getNewStatus());
            event.setPerformedBy(history.getChangedBy());
            event.setMessage(history.getNote());
            events.add(event);
        }

        events.sort(Comparator.comparing(RfiTimelineEventDto::getTimestamp));
        return events;
    }

    @Override
    public Rfi resubmitRfi(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception {
        return sendFollowUpAndTransition(
            rfiId, message, attachments, performedBy,
            RfiStatus.RESUBMITTED,
            "A message is required to resubmit",
            "Resubmitted in the same thread",
            "Resubmitted in the same thread with %d attachment(s)"
        );
    }

    /**
     * Reply to an RFI. The status is decided by WHO replies (see RfiStatusPolicy):
     *   CC  -> RESUBMITTED
     *   TO  -> RESPONSE_RECEIVED, or RESUBMITTED when explicitResubmit is true
     * Anyone not on the To/CC list gets 403 and nothing is sent.
     */
    @Override
    public Rfi replyToRfi(Long rfiId, String message, List<MultipartFile> attachments,
                          boolean explicitResubmit, String performedBy) throws Exception {
        Rfi rfi = getRfiById(rfiId);
        RfiParticipantRole role = rfiAccessService.requireParticipant(rfi, performedBy);
        RfiStatus targetStatus = RfiStatusPolicy.statusForReply(role, explicitResubmit);

        boolean resubmitted = targetStatus == RfiStatus.RESUBMITTED;
        return sendFollowUpAndTransition(
            rfiId, message, attachments, performedBy,
            targetStatus,
            "A message is required to reply",
            resubmitted ? "Resubmitted in the same thread (" + role + " participant)"
                        : "Reply sent in the same thread (" + role + " participant)",
            (resubmitted ? "Resubmitted" : "Reply sent") + " in the same thread with %d attachment(s) (" + role + " participant)"
        );
    }

    /** The statuses in which an RFI is still waiting for the other side, so a reminder makes sense. */
    private static final Set<RfiStatus> REMINDABLE_STATUSES = java.util.EnumSet.of(
            RfiStatus.SUBMITTED, RfiStatus.ISSUED, RfiStatus.SENT, RfiStatus.OPEN, RfiStatus.AWAITING_RESPONSE,
            RfiStatus.OUTSTANDING, RfiStatus.RESUBMITTED, RfiStatus.REOPENED);
    private static final int MAX_REMINDER_CHARS = 2000;

    @Override
    public Rfi remindRfi(Long rfiId, String message, String performedBy) throws Exception {
        Rfi rfi = getRfiById(rfiId);
        requireNotOldRfi(rfi);
        if (rfi.getTeamType() != RfiTeamType.INTERNAL) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Reminders can only be sent on internal RFIs.");
        }
        if (performedBy == null || rfi.getSentBy() == null
                || !performedBy.trim().equalsIgnoreCase(rfi.getSentBy().trim())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Only the person who sent RFI " + rfi.getRfiNumber() + " can send a reminder.");
        }
        // Still inside the Checker / Owner review (not sent to the other side yet): nobody is waiting for a reply.
        if (rfi.getInternalStage() != null && rfi.getInternalStage() != RfiInternalStage.DISPATCHED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " has not been sent yet, so there is nobody to remind.");
        }
        if (!REMINDABLE_STATUSES.contains(rfi.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " is not waiting for a reply (status: " + rfi.getStatus() + ").");
        }
        String text = message == null ? "" : message.trim();
        if (text.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The reminder message is empty.");
        }
        if (text.length() > MAX_REMINDER_CHARS) {
            text = text.substring(0, MAX_REMINDER_CHARS);
        }
        // Same thread, same recipients, SAME status: only a timeline entry and the email itself are added.
        return sendFollowUpAndTransition(
            rfiId, text, null, performedBy,
            rfi.getStatus(),
            "The reminder message is empty",
            "Reminder sent in the same thread",
            "Reminder sent in the same thread with %d attachment(s)"
        );
    }

    @Override
    public Rfi reopenRfi(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception {
        return sendFollowUpAndTransition(
            rfiId, message, attachments, performedBy,
            RfiStatus.REOPENED,
            "A message is required to reopen",
            "Reopened in the same thread",
            "Reopened in the same thread with %d attachment(s)"
        );
    }

    /**
     * Sends a follow-up message (resubmit/reopen) into the SAME EXISTING Gmail thread.
     *
     * Same-thread rules (all three must hold or Gmail starts a new thread):
     *  1. threadId       = rfi.getGmailThreadId()  (original thread)
     *  2. In-Reply-To /
     *     References     = the REAL RFC 822 Message-ID of the last message in that thread
     *                      (GmailEmailService reads it from Gmail — the DB only stores
     *                      Gmail's internal id, which is not a valid Message-ID)
     *  3. Subject        = the thread's own subject (GmailEmailService reads it too)
     *  4. Mailbox        = the account that owns the thread, i.e. rfi.getSentBy() —
     *                      NOT whoever happens to click Resubmit.
     */
    private Rfi sendFollowUpAndTransition(
            Long rfiId,
            String message,
            List<MultipartFile> attachments,
            String performedBy,
            RfiStatus targetStatus,
            String blankMessageError,
            String noteNoAttachments,
            String noteWithAttachmentsFormat
    ) throws Exception {
        return sendFollowUpAndTransition(rfiId, message, attachments, performedBy, targetStatus,
                blankMessageError, noteNoAttachments, noteWithAttachmentsFormat, null);
    }

    private Rfi sendFollowUpAndTransition(
            Long rfiId,
            String message,
            List<MultipartFile> attachments,
            String performedBy,
            RfiStatus targetStatus,
            String blankMessageError,
            String noteNoAttachments,
            String noteWithAttachmentsFormat,
            RfiInternalStage stageAfter
    ) throws Exception {
        return sendFollowUpAndTransition(rfiId, message, attachments, performedBy, targetStatus,
                blankMessageError, noteNoAttachments, noteWithAttachmentsFormat, stageAfter, null, null);
    }

    /**
     * @param stageAfter   if not null, the internal workflow stage is set in the SAME transaction as the status.
     * @param notifyDetail extra text for the status-change notification (e.g. the Checker's feedback); may be null.
     * @param inTx         runs on the managed RFI inside that same transaction, BEFORE the stage / status are set
     *                     (the Checker's approval uses it to hand the RFI to the Owner); may be null.
     */
    private Rfi sendFollowUpAndTransition(
            Long rfiId,
            String message,
            List<MultipartFile> attachments,
            String performedBy,
            RfiStatus targetStatus,
            String blankMessageError,
            String noteNoAttachments,
            String noteWithAttachmentsFormat,
            RfiInternalStage stageAfter,
            String notifyDetail,
            Consumer<Rfi> inTx
    ) throws Exception {
        // Access check FIRST - before any file is stored or email is sent.
        // Only people on the To/CC list may reply / resubmit / reopen.
        requireNoPendingSave(rfiId);   // the previous email of this RFI is still being saved: never send a second one
        Rfi rfi = getRfiById(rfiId);
        requireNotOldRfi(rfi);   // an old RFI is never replied to / resubmitted / reopened from the app
        if (rfi.getTeamType() == RfiTeamType.INTERNAL && rfi.getInternalStage() == RfiInternalStage.DRAFT_OWNER) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " was approved and is waiting for the Owner to send it to the client");
        }
        RfiParticipantRole actorRole = rfiAccessService.requireParticipant(rfi, performedBy);

        // FIX: Closed / Cancelled are locked ON THE SERVER (before, only the screen hid the buttons).
        // A reply or resubmit can no longer quietly bring a finished RFI back to life, which also
        // makes the in-app path behave like the email path (an email never moves a Closed/Cancelled RFI).
        //   CANCELLED -> nothing can be sent or changed.
        //   CLOSED    -> only "Reopen" is allowed; reply / resubmit must wait until it is reopened.
        //   Reopen    -> only a CLOSED RFI can be reopened.
        final RfiStatus currentStatus = rfi.getStatus();
        if (currentStatus == RfiStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " is Cancelled, so nothing can be sent on it.");
        }
        if (currentStatus == RfiStatus.CLOSED && targetStatus != RfiStatus.REOPENED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " is Closed. Press Reopen first, then you can reply or resubmit.");
        }
        if (targetStatus == RfiStatus.REOPENED && currentStatus != RfiStatus.CLOSED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Only a Closed RFI can be reopened. RFI " + rfi.getRfiNumber() + " is " + currentStatus + ".");
        }

        if (message == null || message.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, blankMessageError);
        }

        // ── Ensure RFI has a Gmail thread ID (must exist for follow-ups) ──
        // (A "Without mail" RFI has no Gmail thread by design.)
        if (!rfi.isInAppOnly() && (rfi.getGmailThreadId() == null || rfi.getGmailThreadId().isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Cannot resubmit/reopen: RFI has no Gmail thread ID. Original send may have failed.");
        }

        List<MultipartFile> nonEmptyAttachments = new ArrayList<>();
        if (attachments != null) {
            for (MultipartFile f : attachments) {
                if (f != null && !f.isEmpty()) {
                    nonEmptyAttachments.add(f);
                }
            }
        }

        // FIX: only safe, expected file types may be attached (before, ANY file type went through).
        validateFollowUpFiles(nonEmptyAttachments);

        // Memory guard: the files are held in RAM while the email is built and sent.
        long totalBytes = 0;
        for (MultipartFile f : nonEmptyAttachments) {
            totalBytes += f.getSize();
        }
        if (totalBytes > maxFollowUpTotalBytes) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "The attached files are too large (maximum " + (maxFollowUpTotalBytes / (1024 * 1024))
                            + " MB in total). Please send fewer or smaller files.");
        }

        // "Without mail": the reply is saved inside the app only - no Gmail, no thread, no email.
        if (rfi.isInAppOnly()) {
            return recordInAppFollowUp(rfi, message, nonEmptyAttachments, totalBytes, performedBy, actorRole,
                    targetStatus, noteNoAttachments, noteWithAttachmentsFormat, stageAfter, null,
                    notifyDetail, inTx);
        }

        // Records only (no bytes yet): after the email is sent the files are read from the Gmail
        // thread; see linkSentAttachments below.
        List<Attachment> savedAttachments = new ArrayList<>();
        if (!nonEmptyAttachments.isEmpty()) {
            savedAttachments = fileStorageService.storePlaceholders(nonEmptyAttachments, performedBy);
        }

        // Fallback only — GmailEmailService replaces this with the thread's real subject.
        String replySubject = "Re: " + rfi.getGeneratedEmailSubject();

        // Gmail internal id of the newest message we know about in this thread
        // (either our own last send or the recipient's latest reply). It's only a HINT:
        // GmailEmailService looks up its real Message-ID header, and if this is null
        // or not found it simply uses the last message of the thread.
        String lastGmailMessageId = rfiEmailMessageRepository
                .findFirstByRfiIdOrderByMessageDateDesc(rfiId)
                .map(RfiEmailMessage::getGmailMessageId)
                .orElse(null);

        log.info("Follow-up on RFI {}: threadId={}, lastGmailMessageId={}, performedBy={}, sentBy={}",
                rfi.getRfiNumber(), rfi.getGmailThreadId(), lastGmailMessageId, performedBy, rfi.getSentBy());

        // Carry forward the same CC list the RFI was originally sent with —
        // without this, resubmit/reopen only emailed the "to" address and
        // silently dropped every CC recipient.
        List<String> ccList = new ArrayList<>();
        if (rfi.getCcEmails() != null && !rfi.getCcEmails().isBlank()) {
            for (String raw : rfi.getCcEmails().split("[,;]")) {
                String trimmed = raw.trim();
                if (!trimmed.isEmpty()) {
                    ccList.add(trimmed);
                }
            }
        }

        // WHO sends this email?
        //  - The RFI creator replying/resubmitting: the Gmail thread is in THEIR mailbox,
        //    so it is sent from their account into that thread (unchanged behaviour).
        //  - Anyone else (e.g. a CC person): the email is sent from THAT PERSON'S OWN
        //    connected Gmail, so Gmail's From header, the stored From address and the
        //    timeline all show the person who actually replied — not the RFI creator.
        String threadOwner = (rfi.getSentBy() != null && !rfi.getSentBy().isBlank())
                ? rfi.getSentBy() : performedBy;
        boolean replierIsThreadOwner = performedBy != null
                && performedBy.trim().equalsIgnoreCase(threadOwner.trim());
        String sendAsUser = replierIsThreadOwner ? threadOwner : performedBy;

        SenderCredentials creds;
        try {
            creds = resolveSenderCredentials(sendAsUser);
        } catch (ResponseStatusException e) {
            for (Attachment a : savedAttachments) {
                attachmentRepository.delete(a);
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    replierIsThreadOwner
                            ? "This RFI's email thread belongs to " + threadOwner + "'s Gmail account, so the "
                                    + "follow-up must be sent from it. " + e.getReason()
                            : "Your reply is sent from your own Gmail account. " + e.getReason());
        }

        // Which Gmail thread / message to reply into, in the SENDING account's mailbox.
        // Gmail thread ids are per mailbox: the creator's thread id means nothing in a CC
        // person's mailbox, so for them the same RFI email is found by its unique subject.
        String threadIdToUse = rfi.getGmailThreadId();
        String anchorGmailMessageId = lastGmailMessageId;
        if (!replierIsThreadOwner) {
            anchorGmailMessageId = null; // newest message of the thread in THEIR mailbox
            try {
                List<String> found = emailService.searchThreadIdsBySubject(
                        rfi.getGeneratedEmailSubject(), creds.refreshToken, creds.clientId, creds.clientSecret);
                if (found.size() == 1) {
                    threadIdToUse = found.get(0);
                } else {
                    for (Attachment a : savedAttachments) {
                        attachmentRepository.delete(a);
                    }
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            found.isEmpty()
                                    ? "This RFI's email was not found in your connected Gmail (" + creds.fromEmail
                                            + "). The Gmail connected in RFI Settings must be the address this RFI was CC'd to."
                                    : "More than one Gmail thread in your mailbox matches this RFI's subject, "
                                            + "so the reply was not sent to avoid replying in the wrong thread.");
                }
            } catch (ResponseStatusException e) {
                throw e;
            } catch (Exception e) {
                for (Attachment a : savedAttachments) {
                    attachmentRepository.delete(a);
                }
                throw RfiErrors.build(HttpStatus.BAD_GATEWAY, "Could not look up this RFI in your Gmail", e);
            }
        }

        // Recipients. For the creator: same as before (To = recipient, CC = original CC list).
        // For anyone else: the reply goes to everyone on the RFI EXCEPT the replier, and the
        // RFI creator is included so the reply also lands in the creator's mailbox / sync.
        String toAddress = rfi.getRecipientEmail();
        List<String> ccForSend = new ArrayList<>(ccList);
        if (!replierIsThreadOwner) {
            String replierNorm = RfiAccessService.normalizeEmail(creds.fromEmail);
            java.util.Map<String, String> others = new java.util.LinkedHashMap<>();
            if (replierNorm != null && replierNorm.equals(RfiAccessService.normalizeEmail(toAddress))) {
                toAddress = rfi.getSenderEmail();            // the "To" person replying -> goes back to the creator
            } else if (rfi.getSenderEmail() != null) {
                others.put(String.valueOf(RfiAccessService.normalizeEmail(rfi.getSenderEmail())), rfi.getSenderEmail());
            }
            for (String cc : ccList) {
                others.putIfAbsent(String.valueOf(RfiAccessService.normalizeEmail(cc)), cc);
            }
            String toNorm = RfiAccessService.normalizeEmail(toAddress);
            others.remove(String.valueOf(replierNorm));
            others.remove(String.valueOf(toNorm));
            ccForSend = new ArrayList<>(others.values());
        }

        GmailSendResult sendResult;
        try {
            List<byte[]> bytesList = new ArrayList<>();
            List<String> filenames = new ArrayList<>();
            List<String> contentTypes = new ArrayList<>();
            for (MultipartFile f : nonEmptyAttachments) {
                bytesList.add(f.getBytes());
                filenames.add(f.getOriginalFilename());
                contentTypes.add(f.getContentType());
            }

            // GmailEmailService turns threadId + anchor message id into the real
            // In-Reply-To / References / Subject so the reply lands in the same thread.
            sendResult = emailService.sendReplyInThread(
                    toAddress,
                    replySubject,
                    message,
                    bytesList,
                    filenames,
                    contentTypes,
                    replierIsThreadOwner ? rfi.getSenderEmail() : null,   // Reply-To: only for the creator
                    ccForSend,
                    threadIdToUse,
                    anchorGmailMessageId,
                    creds.refreshToken,
                    creds.fromEmail,
                    replierIsThreadOwner ? rfi.getSenderName() : sendAsUser,   // From display name
                    creds.clientId,
                    creds.clientSecret
            );
        } catch (Exception e) {
            for (Attachment a : savedAttachments) {
                attachmentRepository.delete(a);
            }
            throw RfiErrors.build(HttpStatus.BAD_GATEWAY, "Failed to send the follow-up email", e);
        }

        // ── The email is out: point each attachment at its copy in the Gmail thread ──
        // The sent message sits in the SENDING account's mailbox (sendAsUser). Never throws; any
        // file that can't be found there is kept in the database instead.
        if (!savedAttachments.isEmpty()) {
            gmailAttachmentService.linkSentAttachments(
                    savedAttachments, nonEmptyAttachments, sendResult.getMessageId(),
                    sendAsUser, creds.refreshToken, creds.clientId, creds.clientSecret);
        }

        // ── Verify thread ID wasn't lost (should still be the SAME) ──
        String resultThreadId = sendResult.getThreadId();
        if (!threadIdToUse.equals(resultThreadId)) {
            // The email is already sent, so don't throw (a retry would send a duplicate).
            log.error("Thread ID mismatch after follow-up on RFI {}! Expected: {}, Got: {}. "
                    + "Gmail created a new thread instead of replying.",
                    rfi.getRfiNumber(), threadIdToUse, resultThreadId);
        }

        // The CC person's Gmail has the same email under a different Gmail id; the Message-ID
        // header is the same everywhere, so remember it and the creator's sync skips it instead
        // of importing a duplicate. (A Gmail call - done BEFORE the database transaction opens.)
        final String rfcMessageId = replierIsThreadOwner ? null : emailService.fetchRfcMessageId(
                sendResult.getMessageId(), creds.refreshToken, creds.clientId, creds.clientSecret);

        // ── Everything the email changed in the database, in ONE short transaction ──
        final String historyNote = savedAttachments.isEmpty()
                ? noteNoAttachments
                : String.format(noteWithAttachmentsFormat, savedAttachments.size());
        final List<Attachment> attachmentsToLink = new ArrayList<>(savedAttachments);
        final String toForRecord = toAddress;
        final List<String> ccForRecord = new ArrayList<>(ccForSend);
        final String replySubjectFinal = replySubject;
        final String fromForRecord = replierIsThreadOwner ? rfi.getSenderEmail() : creds.fromEmail;
        final boolean ownerReply = replierIsThreadOwner;

        return this.<Rfi>persistAfterSend("follow-up on RFI " + rfi.getRfiNumber(), sendResult, () -> tx().<Rfi>execute(status -> {
            // Re-read inside the transaction (with a row lock): the RFI loaded above is detached by now.
            Rfi managed = rfiRepository.findByIdForUpdate(rfiId)
                    .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));

            // Do NOT overwrite the thread ID - it should remain the ORIGINAL one
            // (only set if somehow it was null initially, which shouldn't happen)
            if (managed.getGmailThreadId() == null || managed.getGmailThreadId().isBlank()) {
                managed.setGmailThreadId(resultThreadId);
            }

            // B1: the checks at the top of this method ran BEFORE the email was sent. If someone cancelled / closed /
            // reopened the RFI while the email was on its way, that decision wins: the email cannot be un-sent, so it is
            // recorded on the timeline, but the status (and workflow step) are left exactly as that person set them.
            final RfiStatus statusNow = managed.getStatus();
            final boolean lockedNow = statusNow == RfiStatus.CANCELLED
                    || (statusNow == RfiStatus.CLOSED && targetStatus != RfiStatus.REOPENED)
                    || (targetStatus == RfiStatus.REOPENED && statusNow != RfiStatus.CLOSED);
            if (!lockedNow) {
                if (inTx != null) {
                    inTx.accept(managed);
                }
                if (stageAfter != null) {
                    managed.setInternalStage(stageAfter);
                }
            }

            // Status + history + notifications in the one shared place. The history
            // row is written even if the status is already the target, so every
            // reply/resubmit shows on the timeline.
            Rfi saved = rfiStatusTransitionService.transition(
                    managed, lockedNow ? statusNow : targetStatus, performedBy, actorRole, RfiActionSource.APP,
                    lockedNow ? historyNote + " (status left as " + statusNow + ": it was changed while this email was being sent)"
                              : historyNote,
                    true, notifyDetail);

            RfiEmailMessage outgoing = new RfiEmailMessage();
            outgoing.setRfi(saved);
            outgoing.setDirection(RfiEmailDirection.OUTGOING);
            outgoing.setGmailMessageId(sendResult.getMessageId());
            // Keep the RFI's own thread id on the record even when a CC person's mailbox used another.
            outgoing.setGmailThreadId(ownerReply ? resultThreadId : managed.getGmailThreadId());
            // The address that REALLY sent it: the creator's, or the CC person's own Gmail.
            outgoing.setFromAddress(fromForRecord);
            outgoing.setToAddress(toForRecord);
            outgoing.setCcAddress(ccForRecord.isEmpty() ? null : String.join(", ", ccForRecord));
            outgoing.setRfcMessageId(rfcMessageId);
            outgoing.setSubject(replySubjectFinal);
            outgoing.setBodyText(EmailBodyCleaner.cap(message, storedBodyMaxChars));
            outgoing.setSnippet(message.length() > 200 ? message.substring(0, 200) : message);
            outgoing.setMessageDate(LocalDateTime.now());
            outgoing.getAttachments().addAll(attachmentsToLink);
            rfiEmailMessageRepository.save(outgoing);

            return saved;
        }), () -> { markSavePending(rfiId); return rfi; }, () -> clearSavePending(rfiId));
    }

    /**
     * Reply / resubmit / reopen on a "Without mail" RFI. Same result as the email version (status change,
     * history row, notifications, a message on the timeline), but NOTHING is emailed and Gmail is not used.
     *
     * Kept small on purpose: one short row per message (no snippet, no Gmail ids, no subject copy) and
     * the files go in as plain bytes, only when someone actually attached one.
     */
    private Rfi recordInAppFollowUp(
            Rfi rfi,
            String message,
            List<MultipartFile> files,
            long totalBytes,
            String performedBy,
            RfiParticipantRole actorRole,
            RfiStatus targetStatus,
            String noteNoAttachments,
            String noteWithAttachmentsFormat,
            RfiInternalStage stageAfter,
            String toOverride
    ) throws Exception {
        return recordInAppFollowUp(rfi, message, files, totalBytes, performedBy, actorRole, targetStatus,
                noteNoAttachments, noteWithAttachmentsFormat, stageAfter, toOverride, null, null);
    }

    /** @param notifyDetail see sendFollowUpAndTransition. @param inTx see sendFollowUpAndTransition. */
    private Rfi recordInAppFollowUp(
            Rfi rfi,
            String message,
            List<MultipartFile> files,
            long totalBytes,
            String performedBy,
            RfiParticipantRole actorRole,
            RfiStatus targetStatus,
            String noteNoAttachments,
            String noteWithAttachmentsFormat,
            RfiInternalStage stageAfter,
            String toOverride,
            String notifyDetail,
            Consumer<Rfi> inTx
    ) throws Exception {
        validateFollowUpFiles(files);   // same file-type rule for in-app (no email) messages
        if (totalBytes > inAppMaxFollowUpBytes) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "The attached files are too large for an in-app RFI (maximum "
                            + (inAppMaxFollowUpBytes / (1024 * 1024)) + " MB in total).");
        }
        for (MultipartFile f : files) {
            if (f.getSize() > inAppMaxAttachmentBytes) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                        "\"" + f.getOriginalFilename() + "\" is too large for an in-app RFI (maximum "
                                + (inAppMaxAttachmentBytes / (1024 * 1024)) + " MB per file).");
            }
        }

        // Who it is from and who it is for. Everybody on the RFI is addressed except the person writing.
        final boolean fromCreator = performedBy != null && rfi.getSentBy() != null
                && performedBy.trim().equalsIgnoreCase(rfi.getSentBy().trim());
        String fromEmail = rfiAccessService.emailOfUser(performedBy);
        if (fromEmail == null || fromEmail.isBlank()) {
            fromEmail = fromCreator && rfi.getSenderEmail() != null ? rfi.getSenderEmail() : String.valueOf(performedBy);
        }
        final String fromNorm = RfiAccessService.normalizeEmail(fromEmail);
        // toOverride: the message must go to one specific person (the Owner sending back to the Checker).
        final String toAddress = (toOverride != null && !toOverride.isBlank()) ? toOverride
                : (fromCreator || rfi.getSenderEmail() == null ? rfi.getRecipientEmail() : rfi.getSenderEmail());

        final Set<String> toNorms = new HashSet<>();
        for (String a : parseCcList(toAddress.replace(';', ','))) {
            toNorms.add(String.valueOf(RfiAccessService.normalizeEmail(a)));
        }
        final Map<String, String> others = new LinkedHashMap<>();
        if (rfi.getSenderEmail() != null) {
            others.putIfAbsent(String.valueOf(RfiAccessService.normalizeEmail(rfi.getSenderEmail())), rfi.getSenderEmail());
        }
        for (String a : parseCcList(String.valueOf(rfi.getRecipientEmail()).replace(';', ','))) {
            others.putIfAbsent(String.valueOf(RfiAccessService.normalizeEmail(a)), a);
        }
        for (String a : parseCcList(String.valueOf(rfi.getCcEmails() == null ? "" : rfi.getCcEmails()).replace(';', ','))) {
            others.putIfAbsent(String.valueOf(RfiAccessService.normalizeEmail(a)), a);
        }
        others.remove(String.valueOf(fromNorm));
        for (String n : toNorms) {
            others.remove(n);
        }
        final String ccForRecord = others.isEmpty() ? null : String.join(", ", others.values());
        final String fromForRecord = fromEmail;

        // Files: plain bytes in the database (only when something was attached).
        final List<Attachment> saved = files.isEmpty()
                ? new ArrayList<>() : new ArrayList<>(fileStorageService.storeFiles(files, performedBy));

        final String historyNote = saved.isEmpty()
                ? noteNoAttachments
                : String.format(noteWithAttachmentsFormat, saved.size());
        final Long rfiId = rfi.getId();
        try {
            return tx().<Rfi>execute(status -> {
                // Re-read inside the transaction (with a row lock): the RFI loaded earlier is detached by now.
                Rfi managed = rfiRepository.findByIdForUpdate(rfiId)
                        .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));
                // B1: nothing was emailed on this path, so if the RFI was cancelled / closed meanwhile we can simply refuse.
                final RfiStatus statusNow = managed.getStatus();
                if (statusNow == RfiStatus.CANCELLED
                        || (statusNow == RfiStatus.CLOSED && targetStatus != RfiStatus.REOPENED)
                        || (targetStatus == RfiStatus.REOPENED && statusNow != RfiStatus.CLOSED)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "RFI " + managed.getRfiNumber() + " was just changed to " + statusNow + " by someone else. Nothing was saved.");
                }
                if (inTx != null) {
                    inTx.accept(managed);
                }
                if (stageAfter != null) {
                    managed.setInternalStage(stageAfter);
                }
                Rfi savedRfi = rfiStatusTransitionService.transition(
                        managed, targetStatus, performedBy, actorRole, RfiActionSource.APP, historyNote, true, notifyDetail);

                RfiEmailMessage msg = new RfiEmailMessage();
                msg.setRfi(savedRfi);
                msg.setDirection(RfiEmailDirection.OUTGOING);
                // No Gmail ids, no subject, no snippet: this row is just who said what, and when.
                msg.setFromAddress(fromForRecord);
                msg.setToAddress(toAddress);
                msg.setCcAddress(ccForRecord);
                msg.setBodyText(EmailBodyCleaner.cap(message, storedBodyMaxChars));
                msg.setMessageDate(LocalDateTime.now());
                msg.getAttachments().addAll(saved);
                rfiEmailMessageRepository.save(msg);
                return savedRfi;
            });
        } catch (RuntimeException e) {
            for (Attachment a : saved) {
                try {
                    attachmentRepository.delete(a);
                } catch (RuntimeException ignored) {
                    // best-effort clean-up; the original error is what matters
                }
            }
            throw e;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    //  INTERNAL WORKFLOW: Drafter -> Checker -> Owner -> Client
    //
    //  1. Drafter creates an INTERNAL RFI addressed to the Checker      -> OPEN
    //  2. Checker either
    //       sends it back (UNDER_REVIEW / OUTSTANDING) -> Drafter fixes and resubmits -> OPEN
    //       or approves it                           -> INTERNAL_APPROVED
    //  3. Approval keeps the SAME record (no new RFI is created): status DRAFTING (shown as "Draft"),
    //     stage DRAFT_OWNER. It is still INTERNAL (teamType), still numbered iRFI#005, and nothing
    //     has been emailed to the client.
    //  4. Owner edits it, enters To / CC and sends it ("Approve & Send"): ONLY NOW the record
    //     becomes external: iRFI#005 -> RFI#005, teamType EXTERNAL, status OPEN.
    //
    //  One record, one number (only the prefix changes, when it is sent). The internal emails, status history
    //  and files stay on it; a PROCESS_TRANSITION marker shows the moment it went external, and the
    //  public client page only shows what happened after that moment (see PublicRfiShareService).
    //  Generated drafts created by the older version (sourceRfiId set) are still sent as before.
    // ═════════════════════════════════════════════════════════════════════

    /** The given Owner, or the first user with the OWNER role. 400 when there is none. */
    private String resolveOwner(String requested) {
        if (requested != null && !requested.isBlank()) {
            User user = userRepository.findByUsername(requested.trim())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "No account found for the owner: " + requested.trim()));
            if (!"OWNER".equalsIgnoreCase(user.getRole())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        user.getUsername() + " does not have the OWNER role");
            }
            return user.getUsername();
        }
        List<String> owners = userRepository.findUsernamesByRoles(List.of("OWNER"));
        if (owners.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "No user has the OWNER role, so an internal RFI cannot be routed for final approval");
        }
        return owners.get(0);
    }

    /** Runs the task after the surrounding transaction commits (right away when there is none). */
    private static void afterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        task.run();
                    } catch (Exception e) {
                        log.warn("RFI workflow notification failed: {}", e.getMessage());
                    }
                }
            });
        } else {
            try {
                task.run();
            } catch (Exception e) {
                log.warn("RFI workflow notification failed: {}", e.getMessage());
            }
        }
    }

    /** The RFI must be an INTERNAL-workflow record (not the generated draft, not a plain RFI). */
    private static void requireInternalRecord(Rfi rfi) {
        if (rfi.getInternalStage() == null || rfi.getSourceRfiId() != null
                || rfi.getTeamType() != RfiTeamType.INTERNAL) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "RFI " + rfi.getRfiNumber() + " is not an internal RFI in the review workflow");
        }
    }

    private static void requireChecker(Rfi rfi, String username) {
        if (username == null || rfi.getCheckerUsername() == null
                || !rfi.getCheckerUsername().trim().equalsIgnoreCase(username.trim())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Only the Checker of this RFI can do that");
        }
    }

    /**
     * The RFI must be waiting for its Owner and the user must be an Owner (the Owner it was assigned
     * to, or any user whose account role is OWNER - see RfiAccessService#isOwnerOf):
     *  - an iRFI approved by the Checker (teamType INTERNAL, status INTERNAL_APPROVED), or
     *  - an older generated external draft (status DRAFTING).
     * The Owner does NOT have to be on the RFI's To / CC list: this is the Owner bypass.
     */
    private void requireDraftOwner(Rfi rfi, String username) {
        boolean olderDraft = rfi.getStatus() == RfiStatus.DRAFTING && rfi.getInternalStage() == RfiInternalStage.DRAFT_OWNER;
        boolean approvedIrfi = rfi.getTeamType() == RfiTeamType.INTERNAL && rfi.getSourceRfiId() == null
                && rfi.getStatus() == RfiStatus.INTERNAL_APPROVED && rfi.getInternalStage() == RfiInternalStage.DRAFT_OWNER;
        if (!olderDraft && !approvedIrfi) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " is not waiting to be sent to the client");
        }
        if (!rfiAccessService.isOwnerOf(rfi, username)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Only an Owner can edit this RFI or send it to the client");
        }
    }

    /**
     * The Checker's message (feedback / approval note) + optional files.
     *  - "With mail" RFI: it goes out as a real email INTO THE RFI's ONE Gmail thread, sent from the Checker's
     *    own Gmail (the Checker is the To address; the RFI mail sits in that mailbox). So the text is part of
     *    the email conversation: the Drafter, the CC people and the timeline all see the same single thread.
     *    If the Checker's Gmail cannot send it, NOTHING is saved or changed and the Checker gets a clear
     *    message (never a silent "saved in the app only" that would leave the thread without the reply).
     *  - "Without mail" RFI: there is no thread, so the message is saved inside the app.
     * Status, stage, history and notifications are written in the same single transaction either way.
     */
    private Rfi checkerMessageAndTransition(
            Rfi rfi,
            String message,
            List<MultipartFile> files,
            String performedBy,
            RfiStatus targetStatus,
            String historyNote,
            RfiInternalStage stageAfter,
            String notifyDetail,
            Consumer<Rfi> inTx
    ) throws Exception {
        long totalBytes = 0;
        for (MultipartFile f : files) {
            totalBytes += f.getSize();
        }
        final String historyNoteWithFiles = historyNote.replace("%", "%%") + " (%d attachment(s))";
        final RfiParticipantRole role = rfiAccessService.requireParticipant(rfi, performedBy);

        if (rfi.isInAppOnly()) {
            return recordInAppFollowUp(rfi, message, files, totalBytes, performedBy, role,
                    targetStatus, historyNote, historyNoteWithFiles, stageAfter, null, notifyDetail, inTx);
        }
        try {
            return sendFollowUpAndTransition(
                    rfi.getId(), message, files, performedBy, targetStatus,
                    "A message is required", historyNote, historyNoteWithFiles,
                    stageAfter, notifyDetail, inTx);
        } catch (ResponseStatusException e) {
            // Google refused the Checker's Gmail connection (wrong / changed Client ID or Secret, or an expired
            // token). It is thrown while looking the RFI up in their mailbox, i.e. BEFORE anything was sent.
            final String why = e.getReason() == null ? "" : e.getReason();
            if (e.getStatusCode().value() == HttpStatus.BAD_GATEWAY.value()
                    && (why.startsWith("Could not look up this RFI in your Gmail") || why.equals(RfiErrors.GMAIL_EXPIRED))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Your message was NOT sent and nothing was changed. Google rejected the Gmail connection saved "
                                + "for " + performedBy + " (wrong or expired Client ID / Client Secret / token). "
                                + "Open RFI Settings > Gmail Connection, reconnect it, then try again. "
                                + "It has to be sent from your own Gmail so the reply stays in this RFI's email thread.");
            }
            throw e;
        }
    }

    private static List<MultipartFile> nonEmptyFiles(List<MultipartFile> attachments) {
        List<MultipartFile> files = new ArrayList<>();
        if (attachments != null) {
            for (MultipartFile f : attachments) {
                if (f != null && !f.isEmpty()) {
                    files.add(f);
                }
            }
        }
        return files;
    }

    @Override
    public Rfi requestInternalRevision(Long rfiId, RfiStatus status, String note,
                                       List<MultipartFile> attachments, String performedBy) throws Exception {
        if (status != RfiStatus.UNDER_REVIEW && status != RfiStatus.OUTSTANDING
                && status != RfiStatus.PARTIALLY_ANSWERED) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A revision request must set the status to UNDER_REVIEW, OUTSTANDING or PARTIALLY_ANSWERED");
        }
        if (note == null || note.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Feedback for the Drafter is required when sending an RFI back");
        }
        Rfi rfi = getRfiById(rfiId);
        requireInternalRecord(rfi);
        requireChecker(rfi, performedBy);
        if (rfi.getInternalStage() == RfiInternalStage.APPROVED_INTERNAL
                || rfi.getInternalStage() == RfiInternalStage.DRAFT_OWNER
                || rfi.getStatus() == RfiStatus.CLOSED || rfi.getStatus() == RfiStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " is already " + rfi.getStatus() + " and cannot be sent back");
        }

        final String feedback = note.trim();
        // The note must keep starting with this text: the Drafter's "sent this back to you" box reads it.
        return checkerMessageAndTransition(
                rfi, feedback, nonEmptyFiles(attachments), performedBy, status,
                "Sent back to the Drafter for revision: " + feedback,
                RfiInternalStage.REVISION_REQUESTED,
                "Checker feedback: " + feedback,
                null);
    }

    @Override
    public Rfi resubmitInternalRfi(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception {
        Rfi rfi = getRfiById(rfiId);
        requireInternalRecord(rfi);
        if (performedBy == null || rfi.getSentBy() == null
                || !rfi.getSentBy().trim().equalsIgnoreCase(performedBy.trim())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the Drafter of this RFI can resubmit it");
        }
        if (rfi.getInternalStage() != RfiInternalStage.REVISION_REQUESTED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " was not sent back for revision, so there is nothing to resubmit");
        }
        final boolean hasFiles = !nonEmptyFiles(attachments).isEmpty();
        // A draft the creator sent straight to the Owner (no Checker) goes BACK TO THE OWNER when resubmitted.
        final Rfi resubmitted;
        if (rfi.getDirectToOwnerBy() != null) {
            resubmitted = sendFollowUpAndTransition(
                    rfiId, message, attachments, performedBy,
                    RfiStatus.DRAFTING,
                    "A message describing what you changed is required to resubmit",
                    "Revised and resubmitted to the Owner",
                    "Revised and resubmitted to the Owner with %d attachment(s)",
                    RfiInternalStage.DRAFT_OWNER);
        } else {
            resubmitted = sendFollowUpAndTransition(
                    rfiId, message, attachments, performedBy,
                    RfiStatus.OPEN,
                    "A message describing what you changed is required to resubmit",
                    "Revised and resubmitted to the Checker",
                    "Revised and resubmitted to the Checker with %d attachment(s)",
                    RfiInternalStage.CHECKER_REVIEW);
        }
        // The revised PDF replaces the old one as THE RFI document, so the Checker / Owner approve and
        // send the latest version (PDF 2), not the first one (PDF 1).
        if (hasFiles && adoptLatestPdfAsMainAttachment(rfiId)) {
            return rfiRepository.findById(rfiId).orElse(resubmitted);
        }
        return resubmitted;
    }

    private static boolean looksLikePdf(Attachment a) {
        String type = a.getFileType() == null ? "" : a.getFileType().toLowerCase();
        String name = a.getOriginalName() == null ? "" : a.getOriginalName().toLowerCase();
        return type.contains("pdf") || name.endsWith(".pdf");
    }

    /**
     * After a resubmit: if the message just saved carries a PDF, that (newest) PDF becomes the RFI's main
     * attachment. The main attachment is what the Owner finally sends to the client, so without this the
     * client would get the ORIGINAL PDF even though the Drafter revised it. Other file types are ignored.
     * @return true when the main attachment was replaced
     */
    private boolean adoptLatestPdfAsMainAttachment(Long rfiId) {
        try {
            Boolean changed = tx().execute(status -> {
                Rfi managed = rfiRepository.findById(rfiId).orElse(null);
                if (managed == null) {
                    return Boolean.FALSE;
                }
                RfiEmailMessage latestMsg = rfiEmailMessageRepository
                        .findFirstByRfiIdOrderByMessageDateDesc(rfiId).orElse(null);
                if (latestMsg == null) {
                    return Boolean.FALSE;
                }
                Attachment newest = null;
                for (Attachment a : latestMsg.getAttachments()) {
                    if (looksLikePdf(a) && (newest == null || a.getId() > newest.getId())) {
                        newest = a;   // highest id = uploaded last
                    }
                }
                if (newest == null
                        || (managed.getAttachment() != null && java.util.Objects.equals(managed.getAttachment().getId(), newest.getId()))) {
                    return Boolean.FALSE;
                }
                managed.setAttachment(newest);
                rfiRepository.save(managed);
                return Boolean.TRUE;
            });
            return Boolean.TRUE.equals(changed);
        } catch (RuntimeException e) {
            // The resubmit itself already succeeded; never fail it because of this.
            log.warn("RFI {}: could not make the revised PDF the main attachment: {}", rfiId, e.getMessage());
            return false;
        }
    }

    /**
     * Owner presses "Resubmit" on a draft: it goes back to whoever created it and sent it to the Owner
     * (directToOwnerBy, or the Drafter who sent the RFI). Same pattern as sendBackToChecker: the Owner is not
     * on the email thread, so it is saved inside the app (no email) and the creator is notified. The history
     * note starts with the same prefix as a Checker send-back, so the creator sees the Owner's comments in the
     * "sent this back to you" box.
     */
    @Override
    public Rfi returnDraftToCreator(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception {
        Rfi rfi = getRfiById(rfiId);
        requireInternalRecord(rfi);
        requireDraftOwner(rfi, performedBy);   // right stage + the user is an Owner
        final String creator = (rfi.getDirectToOwnerBy() != null && !rfi.getDirectToOwnerBy().isBlank())
                ? rfi.getDirectToOwnerBy().trim()
                : (rfi.getSentBy() != null ? rfi.getSentBy().trim() : "");
        if (creator.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " has no creator to return it to");
        }
        if (performedBy != null && creator.equalsIgnoreCase(performedBy.trim())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "You created RFI " + rfi.getRfiNumber() + " yourself, so there is nobody to resubmit it to. Use Edit draft instead");
        }
        if (message == null || message.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Comments for " + creator + " are required when returning the draft");
        }
        final String creatorEmail = rfiAccessService.emailOfUser(creator);
        if (creatorEmail == null || creatorEmail.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    creator + " has no email address on their account");
        }
        final RfiParticipantRole role = rfiAccessService.requireParticipant(rfi, performedBy);

        List<MultipartFile> files = new ArrayList<>();
        long totalBytes = 0;
        if (attachments != null) {
            for (MultipartFile f : attachments) {
                if (f != null && !f.isEmpty()) {
                    files.add(f);
                    totalBytes += f.getSize();
                }
            }
        }
        final String feedback = message.trim();
        final String note = "Sent back to the Drafter for revision: " + feedback;
        return recordInAppFollowUp(rfi, feedback, files, totalBytes, performedBy, role,
                RfiStatus.UNDER_REVIEW,
                note,
                note.replace("%", "%%") + " (%d attachment(s))",
                RfiInternalStage.REVISION_REQUESTED,
                creatorEmail);
    }

    /** Throws unless this internal RFI can still be approved (not approved / sent / closed already). */
    private static void assertApprovable(Rfi managed) {
        if (managed.getInternalStage() == RfiInternalStage.APPROVED_INTERNAL
                || managed.getInternalStage() == RfiInternalStage.DRAFT_OWNER
                || managed.getInternalStage() == RfiInternalStage.DISPATCHED
                || managed.getForwardedRfiId() != null
                || managed.getTransitionedAt() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    managed.getDirectToOwnerBy() != null
                            ? "RFI " + managed.getRfiNumber() + " was already sent to the Owner as a draft by "
                                    + managed.getDirectToOwnerBy() + ", so it no longer needs approval"
                            : "RFI " + managed.getRfiNumber() + " was already approved");
        }
        if (managed.getStatus() == RfiStatus.CLOSED || managed.getStatus() == RfiStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + managed.getRfiNumber() + " is " + managed.getStatus() + " and cannot be approved");
        }
    }

    /**
     * The field changes of an approval, on the managed RFI inside the caller's transaction. The SAME record
     * moves on to the Owner as a Draft. Nothing is copied or created: the internal emails, history and the
     * file stay exactly as they are. It stays INTERNAL and keeps its iRFI number until the Owner sends it to
     * the client. Only the text the Owner will send is refreshed, using the number it will carry then (RFI#nnn).
     * The Status itself (DRAFTING, shown as "Draft") is set by the caller's transition.
     */
    private void applyApproval(Rfi managed, User owner, String performedBy,
                               String newSubject, String newBody, boolean newPdf) {
        assertApprovable(managed);
        final String externalNumber = toExternalNumber(managed.getRfiNumber());
        // What the Checker changes while approving (subject / email body / a new PDF). Recorded on the RFI so the
        // Owner is told that this content comes from the Checker and not from the Drafter.
        final List<String> checkerChanges = new ArrayList<>();
        if (newSubject != null && !newSubject.equals(managed.getSubject())) {
            managed.setSubject(newSubject);
            checkerChanges.add("subject");
        }
        managed.setOwnerUsername(owner.getUsername());
        // N11: until it is really sent, the text carries the record's own number (iRFI#nnn); subject and body
        // become RFI#nnn at the moment the Owner sends it (see doDispatchDraft).
        managed.setGeneratedEmailSubject(
                buildGeneratedEmailSubject(managed.getProjectName(), managed.getRfiNumber(), managed.getSubject()));
        final String defaultBody = defaultEmailBody(managed.getProjectName(), managed.getRfiNumber(), managed.getSubject());
        managed.setEmailBody(defaultBody);
        if (newBody != null) {
            final String capped = EmailBodyCleaner.cap(newBody, storedBodyMaxChars);
            if (!capped.equals(defaultBody)) {
                managed.setEmailBody(capped);
                checkerChanges.add("email body");
            }
        }
        if (newPdf) {
            checkerChanges.add("attachment");
        }
        managed.setCheckerUpdateBy(checkerChanges.isEmpty() ? null : performedBy);
        managed.setCheckerUpdateItems(checkerChanges.isEmpty() ? null : String.join(", ", checkerChanges));
        managed.setInternalStage(RfiInternalStage.DRAFT_OWNER);

        // The Owner is told once the approval is really saved.
        final String ownerTitle = "RFI " + managed.getRfiNumber() + " ready to send";
        final String ownerText = managed.getRfiNumber() + " (" + managed.getProjectName() + ") \"" + managed.getSubject()
                + "\" was approved by " + performedBy + " and is now a Draft. Add the client's To / CC and send it: it will go out as "
                + externalNumber + "."
                + (checkerChanges.isEmpty() ? "" : " " + performedBy + " (Checker) updated the " + String.join(", ", checkerChanges)
                        + ": this is the Checker's version, not the Drafter's original.");
        afterCommit(() -> rfiCcNotificationService.notifyUsername(owner.getUsername(), performedBy, ownerTitle, ownerText));
    }

    @Override
    public Rfi approveInternalRfi(Long rfiId, String note, String subject, String emailBody,
                                  List<MultipartFile> attachments, String performedBy) throws Exception {
        Rfi rfi = getRfiById(rfiId);
        requireInternalRecord(rfi);
        requireChecker(rfi, performedBy);

        final String ownerName = (rfi.getOwnerUsername() != null && !rfi.getOwnerUsername().isBlank())
                ? rfi.getOwnerUsername() : resolveOwner(null);
        final User owner = userRepository.findByUsername(ownerName)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "No account found for the owner: " + ownerName));
        if (owner.getEmail() == null || owner.getEmail().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Owner " + ownerName + " has no email address on their account");
        }

        final List<MultipartFile> files = nonEmptyFiles(attachments);
        final String text = note == null ? "" : note.trim();
        // The Checker's update to the email (all optional). Blank = leave as it is.
        final String newSubject = (subject == null || subject.isBlank()) ? null : subject.trim();
        final String newBody = (emailBody == null || emailBody.isBlank()) ? null : emailBody;
        // Only a PDF can become the document that is sent (see adoptLatestPdfAsMainAttachment).
        final boolean newPdf = files.stream().anyMatch(f -> {
            String n = f.getOriginalFilename() == null ? "" : f.getOriginalFilename().toLowerCase();
            String t = f.getContentType() == null ? "" : f.getContentType().toLowerCase();
            return n.endsWith(".pdf") || t.contains("pdf");
        });
        // Status becomes DRAFTING (shown as "Draft") - it turns into a live external RFI (OPEN)
        // only when the Owner sends it to the client (see doDispatchDraft).
        final String approvalNote = text.isEmpty()
                ? "Approved by the Checker; now a Draft, waiting for " + owner.getUsername() + " to send it to the client"
                : "Approved by the Checker (" + text + "); now a Draft, waiting for " + owner.getUsername()
                        + " to send it to the client";

        // The Checker wrote a note and / or attached files: they travel as an email in the RFI's thread
        // (see checkerMessageAndTransition), and the approval is saved in the same transaction as that email.
        if (!text.isEmpty() || !files.isEmpty()) {
            assertApprovable(rfi);   // fail BEFORE anything is emailed
            final String message = text.isEmpty() ? "Approved by the Checker. Please see the attached file(s)." : text;
            final Rfi approved = checkerMessageAndTransition(
                    rfi, message, files, performedBy, RfiStatus.DRAFTING, approvalNote,
                    RfiInternalStage.DRAFT_OWNER, null,
                    managed -> applyApproval(managed, owner, performedBy, newSubject, newBody, newPdf));
            // The Owner must receive the Checker's latest PDF, NOT the Drafter's original one: the newest PDF
            // the Checker shared with the approval becomes THE RFI document by default (the Owner can still
            // pick another PDF, or upload one with "Edit"). Non-PDF files are ignored here.
            if (!files.isEmpty() && adoptLatestPdfAsMainAttachment(rfiId)) {
                return rfiRepository.findById(rfiId).orElse(approved);
            }
            return approved;
        }

        final ReentrantLock projectLock = lockFor(rfi.getProjectName());
        projectLock.lock();   // two clicks must approve only once
        try {
            return tx().<Rfi>execute(status -> {
                // Re-read inside the transaction.
                Rfi managed = rfiRepository.findById(rfiId)
                        .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));
                applyApproval(managed, owner, performedBy, newSubject, newBody, newPdf);
                RfiParticipantRole role = rfiAccessService.roleOfUser(managed, performedBy);
                return rfiStatusTransitionService.transition(managed, RfiStatus.DRAFTING,
                        performedBy, role, RfiActionSource.APP, approvalNote, true);
            });
        } finally {
            projectLock.unlock();
        }
    }

    /**
     * Owner sends the Draft back to the Checker with comments (and optional files). The SAME record goes
     * back to stage CHECKER_REVIEW and status OPEN; the Checker can approve it again or send it back to the
     * Drafter. The Owner is not on the RFI's email thread, so this is always saved inside the app (no email
     * is sent, Gmail is not used); the Checker is notified and sees the message + files on the timeline.
     */
    @Override
    public Rfi sendBackToChecker(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception {
        Rfi rfi = getRfiById(rfiId);
        requireInternalRecord(rfi);
        requireDraftOwner(rfi, performedBy);   // right stage + the user is an Owner
        if (rfi.getDirectToOwnerBy() != null || rfi.getCheckerUsername() == null || rfi.getCheckerUsername().isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " was sent straight to the Owner without a Checker, so there is no Checker to send it back to");
        }
        if (rfi.getOwnerUsername() != null
                && rfi.getOwnerUsername().trim().equalsIgnoreCase(rfi.getCheckerUsername().trim())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "RFI " + rfi.getRfiNumber() + " was approved by its own Owner, so there is no separate Checker to send it back to");
        }
        if (message == null || message.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Comments for the Checker are required when sending the RFI back");
        }
        final String checkerEmail = rfiAccessService.emailOfUser(rfi.getCheckerUsername());
        if (checkerEmail == null || checkerEmail.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Checker " + rfi.getCheckerUsername() + " has no email address on their account");
        }
        final RfiParticipantRole role = rfiAccessService.requireParticipant(rfi, performedBy);

        List<MultipartFile> files = new ArrayList<>();
        long totalBytes = 0;
        if (attachments != null) {
            for (MultipartFile f : attachments) {
                if (f != null && !f.isEmpty()) {
                    files.add(f);
                    totalBytes += f.getSize();
                }
            }
        }
        return recordInAppFollowUp(rfi, message.trim(), files, totalBytes, performedBy, role,
                RfiStatus.OPEN,
                "Sent back to the Checker by the Owner for changes",
                "Sent back to the Checker by the Owner for changes with %d attachment(s)",
                RfiInternalStage.CHECKER_REVIEW,
                checkerEmail);
    }

    @Override
    @Transactional
    public Rfi selectDraftAttachment(Long rfiId, Long attachmentId, String performedBy) throws Exception {
        Rfi draft = getRfiById(rfiId);
        requireDraftOwner(draft, performedBy);   // right stage + the user is an Owner
        if (attachmentId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose the file to send");
        }
        if (draft.getAttachment() != null && java.util.Objects.equals(draft.getAttachment().getId(), attachmentId)) {
            return draft;   // already the file that will be sent
        }
        // Only a file that is already on this RFI's own thread can be chosen (nothing from another RFI).
        Attachment chosen = null;
        for (RfiEmailMessage message : rfiEmailMessageRepository.findByRfiIdOrderByMessageDateAsc(rfiId)) {
            for (Attachment a : message.getAttachments()) {
                if (java.util.Objects.equals(a.getId(), attachmentId)) {
                    chosen = a;
                }
            }
        }
        if (chosen == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "That file is not part of RFI " + draft.getRfiNumber());
        }
        if (!looksLikePdf(chosen)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only a PDF can be sent as the RFI document");
        }
        draft.setAttachment(chosen);
        Rfi saved = rfiRepository.save(draft);
        RfiStatusHistory logged = new RfiStatusHistory();
        logged.setRfi(saved);
        logged.setOldStatus(saved.getStatus());
        logged.setNewStatus(saved.getStatus());
        logged.setChangedBy(performedBy);
        logged.setSource(RfiActionSource.APP);
        logged.setNote("Owner chose \"" + chosen.getOriginalName() + "\" as the RFI document to send to the client");
        rfiStatusHistoryRepository.save(logged);
        return saved;
    }

    @Override
    @Transactional
    public Rfi updateDraft(Long draftId, String subject, String emailBody, MultipartFile attachment, String performedBy) throws Exception {
        Rfi draft = getRfiById(draftId);
        requireDraftOwner(draft, performedBy);

        List<String> changes = new ArrayList<>();
        if (subject != null && !subject.isBlank() && !subject.trim().equals(draft.getSubject())) {
            draft.setSubject(subject.trim());
            draft.setGeneratedEmailSubject(
                    buildGeneratedEmailSubject(draft.getProjectName(), draft.getRfiNumber(), subject.trim()));
            changes.add("subject");
        }
        if (emailBody != null && !emailBody.isBlank()) {
            draft.setEmailBody(EmailBodyCleaner.cap(emailBody, storedBodyMaxChars));
            changes.add("email body");
        }
        Attachment ownerUpload = null;
        if (attachment != null && !attachment.isEmpty()) {
            validatePdf(attachment);
            ownerUpload = fileStorageService.storeBytes(
                    attachment.getBytes(), attachment.getOriginalFilename(), attachment.getContentType(), performedBy);
            // The file the Owner adds is the FINAL submission attachment by default: it is what
            // "Approve & Send" emails to the client (see doDispatchDraft).
            draft.setAttachment(ownerUpload);
            changes.add("attachment");
        }
        if (changes.isEmpty()) {
            return draft;
        }
        if (ownerUpload != null) {
            // Put the Owner's file on the RFI's thread too, so it shows on the timeline as the newest PDF
            // ("Latest") and stays in the Owner's document list if another PDF is picked and then changed back.
            String ownerEmail = rfiAccessService.emailOfUser(performedBy);
            if (ownerEmail == null || ownerEmail.isBlank()) {
                ownerEmail = String.valueOf(performedBy);
            }
            RfiEmailMessage ownerMsg = new RfiEmailMessage();
            ownerMsg.setRfi(draft);
            ownerMsg.setDirection(RfiEmailDirection.OUTGOING);
            ownerMsg.setFromAddress(ownerEmail);
            ownerMsg.setToAddress(draft.getRecipientEmail() != null && !draft.getRecipientEmail().isBlank()
                    ? draft.getRecipientEmail() : ownerEmail);
            ownerMsg.setBodyText("Edited by the Owner: \"" + ownerUpload.getOriginalName()
                    + "\" was added and will be sent to the client as the RFI document.");
            ownerMsg.setMessageDate(LocalDateTime.now());
            ownerMsg.getAttachments().add(ownerUpload);
            rfiEmailMessageRepository.save(ownerMsg);
        }
        if (draft.getTeamType() == RfiTeamType.INTERNAL) {
            // An iRFI waiting for its Owner: save + log the edit, without a status-change notification.
            Rfi savedIrfi = rfiRepository.save(draft);
            RfiStatusHistory edited = new RfiStatusHistory();
            edited.setRfi(savedIrfi);
            edited.setOldStatus(savedIrfi.getStatus());
            edited.setNewStatus(savedIrfi.getStatus());
            edited.setChangedBy(performedBy);
            edited.setSource(RfiActionSource.APP);
            edited.setNote("Edited by the Owner before sending to the client (" + String.join(", ", changes) + ")");
            rfiStatusHistoryRepository.save(edited);
            return savedIrfi;
        }
        return rfiStatusTransitionService.transition(draft, RfiStatus.DRAFTING, performedBy,
                RfiParticipantRole.SENDER, RfiActionSource.APP,
                "Draft edited by the Owner (" + String.join(", ", changes) + ")", true);
    }

    // RFI ids that are being sent to the client right now. A second "Approve & Send" for the same RFI
    // (double click, two tabs) is refused instead of emailing the client twice and converting twice.
    // ── FIX: no second send while the first one is still being saved ─────────────────────────
    // If Gmail already sent the email but the database save failed, the save is parked and retried in the
    // background (PendingSaveRetrier). Until it succeeds the RFI still looks unsent / unchanged on screen,
    // so a person could press Send / Reply / Resubmit again and the client would get the email twice.
    // The RFI id is remembered here (a few bytes per parked RFI, memory only, nothing extra in the database)
    // and the second attempt is refused with a clear message. An entry expires after 2 hours at the latest
    // (the background retrier gives up after about 1 hour), so nothing can stay blocked for ever.
    private static final long SAVE_PENDING_MAX_MS = 2L * 60 * 60 * 1000;
    private final ConcurrentHashMap<Long, Long> savePending = new ConcurrentHashMap<>();

    private void markSavePending(Long rfiId) {
        if (rfiId != null) {
            savePending.put(rfiId, System.currentTimeMillis());
        }
    }

    private void clearSavePending(Long rfiId) {
        if (rfiId != null) {
            savePending.remove(rfiId);
        }
    }

    private void requireNoPendingSave(Long rfiId) {
        if (rfiId == null) {
            return;
        }
        Long since = savePending.get(rfiId);
        if (since == null) {
            return;
        }
        if (System.currentTimeMillis() - since > SAVE_PENDING_MAX_MS) {
            savePending.remove(rfiId, since);
            return;
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT,
                "The email for this RFI was already sent to the client, and the app is still finishing saving it. "
                        + "Do NOT send it again. Please wait a minute, then refresh the page.");
    }

    private final Set<Long> dispatchInFlight = ConcurrentHashMap.newKeySet();

    @Override
    public Rfi dispatchDraft(Long draftId, String toEmails, String ccEmails, String performedBy) throws Exception {
        requireNoPendingSave(draftId);
        if (draftId == null || !dispatchInFlight.add(draftId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This RFI is already being sent to the client. Please wait a moment and refresh.");
        }
        // FIX: the check above only sees THIS server. The shared database claim below also stops a second
        // server (or a second tab hitting another server) from sending the same RFI to the client twice.
        final String claimKey = SubmitDeduplicator.key("dispatch-lock", draftId);
        try {
            submitDeduplicator.claim(claimKey);
        } catch (RuntimeException e) {
            dispatchInFlight.remove(draftId);
            throw e;
        }
        try {
            return doDispatchDraft(draftId, toEmails, ccEmails, performedBy);
        } finally {
            submitDeduplicator.release(claimKey);
            dispatchInFlight.remove(draftId);
        }
    }

    private Rfi doDispatchDraft(Long draftId, String toEmails, String ccEmails, String performedBy) throws Exception {
        final Rfi draft = getRfiById(draftId);
        requireDraftOwner(draft, performedBy);

        // An approved iRFI converts IN PLACE (same record, same number digits); an older generated draft is sent as it is.
        final boolean inPlace = draft.getTeamType() == RfiTeamType.INTERNAL;
        final String outNumber = outgoingNumber(draft);
        final String outSubject = inPlace
                ? buildGeneratedEmailSubject(draft.getProjectName(), outNumber, draft.getSubject())
                : draft.getGeneratedEmailSubject();
        if (inPlace && !outNumber.equals(draft.getRfiNumber())
                && rfiRepository.findRfiNumbersByProjectName(draft.getProjectName()).contains(outNumber)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This project already has an RFI numbered " + outNumber + ", so " + draft.getRfiNumber()
                            + " cannot be converted. Nothing was sent.");
        }

        // ── To / CC: required / optional, every address checked, no address twice ──
        final List<String> toList = parseAddressList(toEmails, "To");
        if (toList.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At least one To address is required");
        }
        final List<String> ccList = new ArrayList<>();
        for (String cc : parseAddressList(ccEmails, "CC")) {
            if (!toList.stream().anyMatch(t -> t.equalsIgnoreCase(cc))) {
                ccList.add(cc);
            }
        }

        // Same rule as when an RFI is created: nobody without Full RFI access on To / CC.
        rfiAccessService.requireFullRfiAccessForRecipients(String.join(", ", toList), ccList);

        final SenderCredentials creds = resolveSenderCredentials(performedBy);
        // The email goes out of the OWNER's Gmail, so the Owner is the sender from now on.
        final String ownerEmail = inPlace ? rfiAccessService.emailOfUser(performedBy) : null;
        final String sendSenderEmail = (ownerEmail != null && !ownerEmail.isBlank()) ? ownerEmail.trim() : draft.getSenderEmail();
        final String sendSenderName = inPlace ? performedBy : draft.getSenderName();
        Set<String> fromAddresses = new HashSet<>();
        fromAddresses.add(String.valueOf(sendSenderEmail).trim().toLowerCase());
        if (creds.fromEmail != null) {
            fromAddresses.add(creds.fromEmail.trim().toLowerCase());
        }
        for (String to : toList) {
            if (fromAddresses.contains(to.toLowerCase())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Your own (From) address can't be used as a To address");
            }
        }
        ccList.removeIf(cc -> fromAddresses.contains(cc.toLowerCase()));

        // ── The file to send: the draft's current attachment, read from Gmail or the database ──
        final Attachment file = draft.getAttachment();
        final byte[] fileBytes = readAttachmentBytes(file);
        final String contentType = (file.getFileType() == null || file.getFileType().isBlank())
                ? MediaType.APPLICATION_PDF_VALUE : file.getFileType();

        final String toJoined = String.join(", ", toList);
        final String ccJoined = ccList.isEmpty() ? null : String.join(", ", ccList);

        // The converted RFI keeps its digits (iRFI#005 -> RFI#005). Park them while sending so nobody on any
        // server can create or send another RFI with the same digits at the same moment.
        final boolean ownDigitsReserved = inPlace && !outNumber.equals(draft.getRfiNumber());
        if (ownDigitsReserved && !rfiNumberReservations.tryReserve(draft.getProjectName(), reservationKey(outNumber))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Number " + outNumber + " is being used by another RFI right now. Nothing was sent. Try again in a moment.");
        }
        try {
            return sendAndSaveDispatch(draft, draftId, performedBy, inPlace, outNumber, outSubject, toList, ccList,
                    toJoined, ccJoined, creds, sendSenderEmail, sendSenderName, file, fileBytes, contentType);
        } finally {
            if (ownDigitsReserved) {
                rfiNumberReservations.release(draft.getProjectName(), reservationKey(outNumber));
            }
        }
    }

    private Rfi sendAndSaveDispatch(Rfi draft, Long draftId, String performedBy, boolean inPlace, String outNumber,
                                    String outSubject, List<String> toList, List<String> ccList,
                                    String toJoined, String ccJoined, SenderCredentials creds,
                                    String sendSenderEmail, String sendSenderName, Attachment file,
                                    byte[] fileBytes, String contentType) throws Exception {
        // N11: the text may still show the iRFI number / an older date - what goes out carries the final subject line.
        final String outBody = inPlace
                ? renumberBody(draft.getEmailBody(), draft.getProjectName(), draft.getSubject(), outSubject)
                : draft.getEmailBody();

        // ── Send (no transaction open) ──
        final GmailSendResult sendResult;
        try {
            sendResult = emailService.sendWithAttachment(
                    toJoined,
                    outSubject,
                    outBody,
                    fileBytes,
                    file.getOriginalName(),
                    contentType,
                    sendSenderEmail,
                    ccList,
                    creds.refreshToken,
                    creds.fromEmail,
                    sendSenderName,
                    creds.clientId,
                    creds.clientSecret);
        } catch (Exception e) {
            throw RfiErrors.build(HttpStatus.BAD_GATEWAY, "Failed to send the RFI email", e);
        }

        // ── The email is out: save everything in ONE short transaction ──
        final Rfi sent = this.<Rfi>persistAfterSend("RFI " + draft.getRfiNumber(), sendResult, () -> tx().<Rfi>execute(status -> {
            // B1: row lock, so a cancel / change made while the email was being sent cannot be silently overwritten.
            Rfi managed = rfiRepository.findByIdForUpdate(draftId)
                    .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + draftId));
            final boolean cancelledMeanwhile = managed.getStatus() == RfiStatus.CANCELLED;
            managed.setEmailBody(outBody);
            managed.setRecipientEmail(toJoined);
            managed.setCcEmails(ccJoined);
            managed.setGmailThreadId(sendResult.getThreadId());
            // Sent to the client by email from here on: an in-app RFI becomes a normal mail RFI
            // (its in-app history stays on the timeline).
            managed.setInAppOnly(false);
            managed.setInternalStage(RfiInternalStage.DISPATCHED);
            // Whoever really sent it is the Owner on record (can be another OWNER account than the one
            // it was first assigned to), so the screens and notes name the right person.
            if (performedBy != null && !performedBy.isBlank()) {
                managed.setOwnerUsername(performedBy.trim());
            }

            if (inPlace) {
                // iRFI -> RFI: same record, same digits. Created BEFORE the history / email rows below
                // so the transition marker always sits ahead of them on the timeline.
                // Remember who drafted it and what it was called ONLY the first time, so the internal
                // identity can never be overwritten by a repeated save.
                if (managed.getInternalRfiNumber() == null) {
                    managed.setInternalRfiNumber(managed.getRfiNumber());
                }
                if (managed.getDraftedBy() == null) {
                    managed.setDraftedBy(managed.getSentBy());
                }
                managed.setRfiNumber(outNumber);
                managed.setGeneratedEmailSubject(outSubject);
                managed.setTeamType(RfiTeamType.EXTERNAL);
                managed.setSentBy(performedBy == null ? null : performedBy.trim());
                managed.setSenderEmail(sendSenderEmail);
                managed.setSenderName(sendSenderName);
                managed.setTransitionedBy(performedBy);
                managed.setTransitionedAt(LocalDateTime.now());
            }

            Rfi saved = rfiStatusTransitionService.transition(managed, RfiStatus.OPEN, performedBy,
                    RfiParticipantRole.SENDER, RfiActionSource.APP,
                    (inPlace ? (managed.getDirectToOwnerBy() != null ? "Sent to the client: " : "Approved and sent to the client: ")
                            : "Sent to the client: ") + toJoined
                            + (cancelledMeanwhile ? " (note: this RFI was Cancelled while it was being sent; the email had already gone out, "
                                    + "so it is now Open - cancel it again if that was not intended)" : ""), true);

            RfiEmailMessage outgoing = new RfiEmailMessage();
            outgoing.setRfi(saved);
            outgoing.setDirection(RfiEmailDirection.OUTGOING);
            outgoing.setGmailMessageId(sendResult.getMessageId());
            outgoing.setGmailThreadId(sendResult.getThreadId());
            outgoing.setFromAddress(saved.getSenderEmail());
            outgoing.setToAddress(toJoined);
            outgoing.setCcAddress(ccJoined);
            outgoing.setSubject(saved.getGeneratedEmailSubject());
            outgoing.setBodyText(saved.getEmailBody());
            String body = saved.getEmailBody();
            outgoing.setSnippet(body.length() > 200 ? body.substring(0, 200) : body);
            outgoing.setMessageDate(LocalDateTime.now());
            outgoing.getAttachments().add(saved.getAttachment());
            rfiEmailMessageRepository.save(outgoing);

            // Same as a normal external send: remember the client's addresses for the next RFI.
            projectStatusRepository.findByProjectName(saved.getProjectName()).ifPresent(p -> {
                p.setRfiRecipientEmail(toJoined);
                p.setRfiCcEmails(ccJoined);
                projectStatusRepository.save(p);
            });
            publicRfiShareService.evictProjectAfterCommit(saved.getProjectName());
            return saved;
        }), () -> { markSavePending(draftId); return draft; }, () -> clearSavePending(draftId));

        // ── After the commit: address book + notifications (can never undo the send) ──
        try {
            for (String to : toList) {
                rfiSettingsService.recordContactUsage(creds.userId, RfiEmailAddressType.TO, to);
            }
            for (String cc : ccList) {
                rfiSettingsService.recordContactUsage(creds.userId, RfiEmailAddressType.CC, cc);
            }
        } catch (Exception e) {
            log.warn("Failed to record TO/CC address(es) for RFI {}: {}", sent.getRfiNumber(), e.getMessage());
        }
        try {
            String text = "RFI " + sent.getRfiNumber() + " (" + sent.getProjectName() + "): \""
                    + sent.getSubject() + "\" was sent to the client by " + performedBy + ".";
            rfiCcNotificationService.notifyCcEmployees(toList, performedBy, "RFI " + sent.getRfiNumber() + " sent", text);
            rfiCcNotificationService.notifyCcEmployees(ccList, performedBy, "RFI " + sent.getRfiNumber() + " sent", text);
            // Tell the people who got it this far: the Drafter and the Checker.
            if (sent.getSourceRfiId() != null) {
                rfiRepository.findById(sent.getSourceRfiId()).ifPresent(src -> {
                    rfiCcNotificationService.notifyUsername(src.getSentBy(), performedBy,
                            "RFI " + sent.getRfiNumber() + " sent to the client", text);
                    rfiCcNotificationService.notifyUsername(src.getCheckerUsername(), performedBy,
                            "RFI " + sent.getRfiNumber() + " sent to the client", text);
                });
            } else if (sent.getTransitionedAt() != null) {
                // Converted in place: tell the Drafter and the Checker it has gone to the client.
                String inPlaceText = (sent.getInternalRfiNumber() != null ? sent.getInternalRfiNumber() : "The iRFI")
                        + " is now " + sent.getRfiNumber() + " (" + sent.getProjectName() + "): \""
                        + sent.getSubject() + "\" was " + (sent.getDirectToOwnerBy() != null ? "" : "approved and ")
                        + "sent to the client by " + performedBy + ".";
                rfiCcNotificationService.notifyUsername(sent.getDraftedBy(), performedBy,
                        "RFI " + sent.getRfiNumber() + " sent to the client", inPlaceText);
                rfiCcNotificationService.notifyUsername(sent.getCheckerUsername(), performedBy,
                        "RFI " + sent.getRfiNumber() + " sent to the client", inPlaceText);
            }
        } catch (Exception e) {
            log.warn("Failed to send dispatch notifications for RFI {}: {}", sent.getRfiNumber(), e.getMessage());
        }
        return sent;
    }

    /** "a@x.com, b@y.com; c@z.com" -> trimmed, valid, de-duplicated list. A bad address is a 400. */
    private static List<String> parseAddressList(String raw, String label) {
        List<String> result = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return result;
        }
        for (String part : raw.split("[,;]")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (!EMAIL_PATTERN.matcher(trimmed).matches()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "\"" + trimmed + "\" is not a valid " + label + " email address");
            }
            if (result.stream().noneMatch(r -> r.equalsIgnoreCase(trimmed))) {
                result.add(trimmed);
            }
        }
        return result;
    }

    // ── Files allowed on a reply / resubmit / reopen / checker message (comma separated, lower-case, no dot).
    // Documents, drawings, pictures and archives common in steel detailing. Programs and web files
    // (exe, bat, js, html, svg, jar, ...) are NOT on the list. Change it in application.properties:
    //   app.rfi.allowed-attachment-extensions=pdf,png,...
    @Value("${app.rfi.allowed-attachment-extensions:pdf,png,jpg,jpeg,gif,webp,bmp,tif,tiff,doc,docx,xls,xlsx,xlsm,csv,txt,rtf,ppt,pptx,dwg,dxf,dwf,ifc,nc1,dstv,sdnf,stp,step,zip,rar,7z,msg,eml}")
    private String allowedAttachmentExtensionsCsv =
            "pdf,png,jpg,jpeg,gif,webp,bmp,tif,tiff,doc,docx,xls,xlsx,xlsm,csv,txt,rtf,ppt,pptx,dwg,dxf,dwf,ifc,nc1,dstv,sdnf,stp,step,zip,rar,7z,msg,eml";

    private volatile Set<String> allowedAttachmentExtensions;

    private Set<String> allowedExtensions() {
        Set<String> set = allowedAttachmentExtensions;
        if (set == null) {
            set = new java.util.LinkedHashSet<>();
            for (String part : allowedAttachmentExtensionsCsv.split(",")) {
                String ext = part.trim().toLowerCase();
                if (ext.startsWith(".")) {
                    ext = ext.substring(1);
                }
                if (!ext.isEmpty()) {
                    set.add(ext);
                }
            }
            allowedAttachmentExtensions = set;
        }
        return set;
    }

    /**
     * Checks the files attached to a follow-up (reply / resubmit / reopen / checker message):
     *  - the file needs a normal name (no line breaks or empty name),
     *  - its type (the part after the last dot) must be on the allowed list,
     *  - a ".pdf" must really be a PDF inside (the name can be faked).
     * The first problem found stops everything BEFORE any file is stored or email is sent.
     */
    private void validateFollowUpFiles(List<MultipartFile> files) {
        if (files == null) {
            return;
        }
        for (MultipartFile f : files) {
            if (f == null || f.isEmpty()) {
                continue;
            }
            String name = f.getOriginalFilename();
            if (name == null || name.isBlank() || name.indexOf('\r') >= 0 || name.indexOf('\n') >= 0
                    || name.indexOf('\0') >= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "One of the attached files has no valid name.");
            }
            String lower = name.trim().toLowerCase();
            int dot = lower.lastIndexOf('.');
            String ext = (dot >= 0 && dot < lower.length() - 1) ? lower.substring(dot + 1) : "";
            if (!allowedExtensions().contains(ext)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "\"" + name + "\" cannot be attached: this file type is not allowed. Allowed types: "
                                + String.join(", ", allowedExtensions()) + ".");
            }
            if ("pdf".equals(ext)) {
                requirePdfContent(f);
            }
        }
    }

    private void validatePdf(MultipartFile file) {
        String name = file.getOriginalFilename();
        boolean looksLikePdf = MediaType.APPLICATION_PDF_VALUE.equalsIgnoreCase(file.getContentType())
                && name != null && name.toLowerCase().endsWith(".pdf");
        if (!looksLikePdf) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only PDF files are accepted");
        }
        requirePdfContent(file);
        if (file.getSize() > maxAttachmentBytes) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "The PDF is too large (maximum " + (maxAttachmentBytes / (1024 * 1024)) + " MB).");
        }
    }

    /**
     * The file NAME and Content-Type come from the browser and can be faked, so also look inside:
     * a real PDF has "%PDF-" in its first 1024 bytes (the PDF standard allows a little junk before it).
     */
    private static void requirePdfContent(MultipartFile file) {
        try (java.io.InputStream in = file.getInputStream()) {
            byte[] head = in.readNBytes(1024);
            String text = new String(head, java.nio.charset.StandardCharsets.ISO_8859_1);
            if (!text.contains("%PDF-")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "This file is not a real PDF. Only PDF files are accepted");
            }
        } catch (java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The PDF could not be read. Please try again.");
        }
    }

    /** The file's bytes, from the Gmail message it lives in or from the database. */
    private byte[] readAttachmentBytes(Attachment file) throws Exception {
        if (file == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This draft has no attachment");
        }
        if (file.isGmailBacked()) {
            try (GmailEmailService.AttachmentContent content = gmailAttachmentService.open(file);
                 java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
                content.writeTo(out);
                return out.toByteArray();
            }
        }
        byte[] bytes = fileStorageService.getFileBytes(file.getId());
        if (bytes == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The attached file could not be found any more. Upload the PDF again and retry.");
        }
        return bytes;
    }

    private static final int MAX_STARTING_RFI_NUMBER = 99999;

    private void validateStartingNumber(Integer startingNumber) {
        if (startingNumber != null && (startingNumber < 1 || startingNumber > MAX_STARTING_RFI_NUMBER)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Starting RFI number must be between 1 and " + MAX_STARTING_RFI_NUMBER);
        }
    }

    /**
     * Picks the next free number and parks it (RfiNumberReservations). The project lock is held only for this
     * split second - NOT while Gmail is sending. If another server grabs the same number first, the next one is tried.
     */
    private String reserveNextRfiNumber(String projectName, Integer startingNumber, RfiTeamType teamType) {
        final ReentrantLock lock = lockFor(projectName);
        boolean locked;
        try {
            locked = lock.tryLock(PROJECT_LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            java.lang.Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The request was interrupted. Please try again.");
        }
        if (!locked) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The server is busy numbering RFIs for this project. Please try again in a moment.");
        }
        try {
            for (int attempt = 0; attempt < 20; attempt++) {
                String candidate = nextRfiNumber(projectName, startingNumber, teamType);
                if (rfiNumberReservations.tryReserve(projectName, reservationKey(candidate))) {
                    return candidate;
                }
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Could not reserve an RFI number for this project. Please try again.");
        } finally {
            lock.unlock();
        }
    }

    /**
     * What is parked in the shared reservation table: only the digits ("#005"), never the prefix. So
     * "iRFI#005" and "RFI#005" are the SAME reservation, and the database (unique key on project + this
     * value) refuses a second one even from another server.
     */
    private static String reservationKey(String number) {
        String digits = number == null ? "" : number.replaceAll("\\D+", "");
        return "#" + digits;
    }

    private static final String EXTERNAL_NUMBER_PREFIX = "RFI#";
    private static final String INTERNAL_NUMBER_PREFIX = "iRFI#";

    /** "iRFI#005" -> "RFI#005": the same digits with the external prefix. An already-external number is returned as is. */
    private static String toExternalNumber(String number) {
        if (number == null) {
            return null;
        }
        int hash = number.indexOf('#');
        return hash < 0 ? number : EXTERNAL_NUMBER_PREFIX + number.substring(hash + 1);
    }

    /** The number the RFI carries when it goes out to the client (an internal one is shown as RFI#nnn from then on). */
    private static String outgoingNumber(Rfi rfi) {
        return rfi.getTeamType() == RfiTeamType.INTERNAL ? toExternalNumber(rfi.getRfiNumber()) : rfi.getRfiNumber();
    }

    /**
     * The numbers that count as "in use": every RFI number except a cancelled one ("iRFI#005-C" has given its
     * number back), plus the numbers parked for RFIs that are being emailed right now.
     */
    private List<String> liveNumbers(String projectName) {
        List<String> live = new ArrayList<>(rfiRepository.findRfiNumbersByProjectName(projectName));
        live.removeIf(RfiServiceImpl::isCancelledNumber);
        live.addAll(rfiNumberReservations.reservedNumbers(projectName));
        return live;
    }

    private static final java.util.regex.Pattern NUMBER_VALUE = java.util.regex.Pattern.compile("#(\\d{1,9})");

    /** "iRFI#005" / "RFI#005" / "#005" -> 5. Returns -1 when the text has no usable number. */
    private static long numberValue(String number) {
        if (number == null) {
            return -1;
        }
        java.util.regex.Matcher m = NUMBER_VALUE.matcher(number);
        if (m.find()) {
            return Long.parseLong(m.group(1));
        }
        String digits = number.replaceAll("\\D+", "");
        return (digits.isEmpty() || digits.length() > 9) ? -1 : Long.parseLong(digits);
    }

    /**
     * Next RFI number for a project. Internal and external RFIs share ONE counter, so an
     * internal "iRFI#005" can later become "RFI#005" without ever clashing with another RFI.
     *  - Project has no live RFIs yet: use {@code startingNumber} if the user supplied one, else 1.
     *  - Project already has RFIs: {@code startingNumber} is ignored; continue from the
     *    highest number issued so far (so a project that started at 50 goes 50, 51, 52 ...).
     *  - A hole left by an email that failed to send (005 missing while 006 exists) is filled first. A number
     *    that was CANCELLED is never a hole: it stays a gap (unless it was the very last one).
     * INTERNAL gets the prefix "iRFI#", everything else "RFI#".
     */
    private String nextRfiNumber(String projectName, Integer startingNumber, RfiTeamType teamType) {
        final List<String> all = rfiRepository.findRfiNumbersByProjectName(projectName);   // incl. cancelled
        return nextRfiNumber(startingNumber, teamType, all,
                rfiNumberReservations.reservedNumbers(projectName),
                all.isEmpty() ? List.of() : rfiRepository.findLegacyRfiNumbersByProjectName(projectName));
    }

    /** Same, without any knowledge of old RFIs (kept so every older caller still compiles). */
    private String nextRfiNumber(Integer startingNumber, RfiTeamType teamType,
                                 List<String> allNumbersIncludingCancelled, List<String> reserved) {
        return nextRfiNumber(startingNumber, teamType, allNumbersIncludingCancelled, reserved, List.of());
    }

    /**
     * The pure calculation behind {@link #nextRfiNumber(String, Integer, RfiTeamType)} (no database access).
     * {@code legacyNumbers}: numbers of OLD RFIs (added with "Add old RFI"). They count as used and as the highest
     * number (a project with old RFI#007 continues at 008), but they are NOT where the "fill a gap left by a failed
     * send" search starts: the numbers between old RFIs belong to old RFIs that were never added.
     */
    private String nextRfiNumber(Integer startingNumber, RfiTeamType teamType,
                                 List<String> allNumbersIncludingCancelled, List<String> reserved,
                                 List<String> legacyNumbers) {
        final String prefix = teamType == RfiTeamType.INTERNAL ? INTERNAL_NUMBER_PREFIX : EXTERNAL_NUMBER_PREFIX;
        List<String> allNumbers = new ArrayList<>(allNumbersIncludingCancelled);   // incl. cancelled
        List<String> existing = new ArrayList<>(allNumbers);
        // A cancelled internal RFI ("iRFI#005-C") has given its number back: the next RFI continues from it.
        existing.removeIf(RfiServiceImpl::isCancelledNumber);
        // Numbers parked for RFIs that are being emailed right now count as taken.
        existing.addAll(reserved);
        if (existing.isEmpty()) {
            int first = (startingNumber != null) ? startingNumber : 1;
            return String.format("%s%03d", prefix, first);
        }
        long highest = 0;
        long maxLive = 0;
        for (String n : existing) {
            long v = numberValue(n);
            if (v < 0) continue;
            maxLive = Math.max(maxLive, v);
        }
        // FIX: base the next number ONLY on the real highest number. Before, the entry COUNT was used as a
        // floor, so a saved RFI plus its not-yet-released reservation counted twice and a number was skipped.
        // The count is kept only as a fallback when no entry has a readable number.
        highest = maxLive > 0 ? maxLive : existing.size();

        // N3: look for a hole between the first and the highest live number. Cancelled numbers count as used here,
        // so only a number that was never given out (a failed send) can be filled.
        Set<Long> used = new HashSet<>();
        Set<Long> legacyValues = new HashSet<>();
        for (String n : legacyNumbers) {
            long v = numberValue(n);
            if (v >= 0) legacyValues.add(v);
        }
        long lowest = Long.MAX_VALUE;
        List<String> usedSources = new ArrayList<>(allNumbers);
        usedSources.addAll(reserved);
        for (String n : usedSources) {
            long v = numberValue(n);
            if (v < 0) continue;
            used.add(v);
            if (!legacyValues.contains(v)) {
                lowest = Math.min(lowest, v);
            }
        }
        for (long candidate = lowest; candidate < maxLive; candidate++) {
            if (!used.contains(candidate)) {
                return String.format("%s%03d", prefix, candidate);
            }
        }
        return String.format("%s%03d", prefix, highest + 1);
    }

    /** B11: an in-app RFI is visible only inside the app, so every To / CC address must belong to an employee. */
    private void requireEmployeeRecipients(String to, List<String> ccList) {
        Set<String> seen = new HashSet<>();
        List<String> all = new ArrayList<>(RfiAccessService.parseEmails(to));
        if (ccList != null) {
            for (String cc : ccList) {
                String normalized = RfiAccessService.normalizeEmail(cc);
                if (normalized != null) {
                    all.add(normalized);
                }
            }
        }
        List<String> strangers = new ArrayList<>();
        for (String address : all) {
            if (address == null || !seen.add(address)) {
                continue;
            }
            if (emailAliasService.findUserByAnyEmail(address).isEmpty()) {
                strangers.add(address);
            }
        }
        if (!strangers.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "An in-app RFI can only be sent to employees. No employee has: " + String.join(", ", strangers)
                            + ". Use \"With mail\" to send to someone outside the team.");
        }
    }
}