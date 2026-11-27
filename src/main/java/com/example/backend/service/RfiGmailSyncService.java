package com.example.backend.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.backend.Exception.ResourceNotFoundException;
import com.example.backend.dto.RfiSyncResultDto;
import com.example.backend.entity.Attachment;
import com.example.backend.entity.Rfi;
import com.example.backend.entity.RfiActionSource;
import com.example.backend.entity.RfiEmailDirection;
import com.example.backend.entity.RfiEmailMessage;
import com.example.backend.entity.RfiInternalStage;
import com.example.backend.entity.RfiParticipantRole;
import com.example.backend.entity.RfiStatus;
import com.example.backend.entity.RfiTeamType;
import com.example.backend.entity.User;
import com.example.backend.repository.RfiEmailMessageRepository;
import com.example.backend.repository.RfiRepository;
import com.example.backend.repository.RfiStatusHistoryRepository;
import com.example.backend.repository.UserRepository;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * Implements "Sync Gmail" / "Check for Replies": pulls every message in an
 * RFI's Gmail thread, stores any that aren't already recorded, and applies
 * the (deliberately conservative) status effects of an incoming reply.
 *
 * HOW A SYNC NOW RUNS (changed from the previous version)
 *
 *   Phase 1 - Gmail only, NO database transaction / connection held
 *       resolve credentials -> (optional) subject search -> fetch thread(s) -> ONE
 *       "which of these ids are already stored?" query.
 *   Phase 2 - one SHORT transaction per new message
 *       reload the RFI -> save the message (+ attachment pointers) -> apply the status effect.
 *
 * Why: with hikari maximum-pool-size=4, holding a connection while waiting for Google meant four
 * simultaneous syncs froze the whole app. And a duplicate-key error inside one big transaction
 * marked it rollback-only, so every message imported before it was thrown away.
 * Now a duplicate only skips that one message.
 *
 * Matching strategy, in order of preference:
 *   1. Rfi.gmailThreadId (set at send time) - the primary, reliable match.
 *   2. No thread id yet (legacy RFIs): ONE subject search. Exactly one hit is adopted as the
 *      thread id; several hits are all read but not adopted (never guessed).
 *   3. "deep" sync (the manual Sync Gmail button on ONE RFI): additionally searches by subject,
 *      to find a reply Gmail put into a brand-new thread. The automatic check and "sync all"
 *      skip that extra search (1 Gmail call per RFI instead of 2).
 */
@Service
@Slf4j
public class RfiGmailSyncService {

    // SECURITY switch. true (default): only emails whose sender Gmail verified may change the status
    // automatically. Set app.rfi.require-authenticated-reply=false to go back to the old behaviour.
    @org.springframework.beans.factory.annotation.Value("${app.rfi.require-authenticated-reply:true}")
    private boolean requireAuthenticatedReply = true;

    // A reply never moves a draft (the RFI has not gone to the client yet). A Closed or Cancelled RFI
    // DOES move: when the client writes back, the RFI becomes "Response Received" and the history says it was
    // Closed / Cancelled before (see applyIncomingReplyEffects).
    private static final Set<RfiStatus> AUTO_TRANSITION_BLOCKED = EnumSet.of(
            RfiStatus.INTERNAL_APPROVED, RfiStatus.DRAFTING);

    /** "Sync all" does not touch these (nothing can change for them). */
    private static final Set<RfiStatus> SYNC_ALL_SKIPPED = EnumSet.of(
            RfiStatus.INTERNAL_APPROVED, RfiStatus.DRAFTING);

    @Autowired
    private RfiRepository rfiRepository;

    @Autowired
    private RfiEmailMessageRepository emailMessageRepository;

    @Autowired
    private RfiStatusHistoryRepository statusHistoryRepository;

    @Autowired
    private GmailEmailService emailService;

    @Autowired
    private FileStorageService fileStorageService;

    // Decides whether an email sender is on the RFI's To/CC list.
    @Autowired
    private RfiAccessService rfiAccessService;

    @Autowired
    private RfiCcNotificationService rfiCcNotificationService;

    // The single place that changes an RFI's status + writes history + notifies.
    @Autowired
    private RfiStatusTransitionService rfiStatusTransitionService;

    // A sync authenticates as the RFI's own sender (RfiSettings), not a global account.
    @Autowired
    private RfiSettingsService rfiSettingsService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RfiEmailAliasService emailAliasService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /** "Sync all" handles at most this many RFIs per request (keeps one HTTP call under the proxy timeout). */
    @Value("${app.rfi.sync-all.max:50}")
    private int syncAllMax = 50;

    /**
     * How many RFIs "Sync all" talks to Gmail about at the same time (1 = one by one, the old behaviour).
     * Waiting for Google is the slow part and uses NO database connection (see syncOne), so a few workers
     * cut the wall-clock time almost proportionally while memory stays tiny (one Gmail thread per worker).
     */
    @Value("${app.rfi.sync-all.parallel:3}")
    private int syncAllParallel = 3;

    private volatile ExecutorService syncPool;
    private final AtomicInteger syncThreadNo = new AtomicInteger();

    /** Small daemon pool, created on first use; idle threads die after 30 s, so it costs nothing at rest. */
    private ExecutorService syncPool() {
        ExecutorService p = syncPool;
        if (p == null) {
            synchronized (this) {
                p = syncPool;
                if (p == null) {
                    int n = Math.max(1, Math.min(syncAllParallel, 6));
                    ThreadPoolExecutor ex = new ThreadPoolExecutor(n, n, 30, TimeUnit.SECONDS,
                            new LinkedBlockingQueue<>(), r -> {
                                Thread t = new Thread(r, "rfi-sync-" + syncThreadNo.incrementAndGet());
                                t.setDaemon(true);
                                return t;
                            });
                    ex.allowCoreThreadTimeOut(true);
                    syncPool = ex;
                    p = ex;
                }
            }
        }
        return p;
    }

    @PreDestroy
    void stopSyncPool() {
        ExecutorService p = syncPool;
        if (p != null) {
            p.shutdownNow();
        }
    }

    private volatile TransactionTemplate txTemplate;

    private TransactionTemplate tx() {
        TransactionTemplate t = txTemplate;
        if (t == null) {
            t = new TransactionTemplate(transactionManager);
            txTemplate = t;
        }
        return t;
    }

    /** Refresh token + Client ID/Secret + Gmail address for the account THIS RFI was actually sent from. */
    private static final class SenderCredentials {
        final Long userId;
        final String username;
        final String refreshToken;
        final String clientId;
        final String clientSecret;
        final String fromEmail;
        SenderCredentials(Long userId, String username, String refreshToken, String clientId, String clientSecret, String fromEmail) {
            this.userId = userId;
            this.username = username;
            this.refreshToken = refreshToken;
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.fromEmail = fromEmail;
        }
    }

    /**
     * Resolves the Gmail account to sync AS — always the RFI's own sender
     * (rfi.getSentBy()), from THEIR OWN RfiSettings row (RFI Settings screen).
     */
    private SenderCredentials resolveSenderCredentials(String sentBy) throws Exception {
        if (sentBy == null || sentBy.isBlank()) {
            throw new Exception("This RFI has no recorded sender to sync Gmail as");
        }
        String username = sentBy.trim();
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new Exception("No account found for: " + username
                        + " (check for a case or whitespace mismatch against the users table)"));

        if (!rfiSettingsService.hasValidSettings(user.getId())) {
            throw new Exception(username + " needs to (re)connect Gmail (email, Client ID, Client Secret "
                    + "and token) in RFI Settings before this RFI can sync — one or more of those fields is "
                    + "missing or the token was previously marked invalid for this account specifically.");
        }

        String token = rfiSettingsService.getDecryptedToken(user.getId());
        String fromEmail = rfiSettingsService.getGmailEmail(user.getId());
        String clientId = rfiSettingsService.getGmailClientId(user.getId());
        String clientSecret = rfiSettingsService.getDecryptedClientSecret(user.getId());
        return new SenderCredentials(user.getId(), username, token, clientId, clientSecret, fromEmail);
    }

    /** Resolves each sender once per "sync all" run (the same person sent most RFIs of a project). */
    private final class CredentialsCache {
        private final Map<String, SenderCredentials> ok = new HashMap<>();
        private final Map<String, Exception> failed = new HashMap<>();

        // synchronized: "sync all" now runs several RFIs at once, and the two maps are plain HashMaps.
        synchronized SenderCredentials get(String sentBy) throws Exception {
            String key = sentBy == null ? "" : sentBy.trim();
            if (ok.containsKey(key)) {
                return ok.get(key);
            }
            if (failed.containsKey(key)) {
                throw failed.get(key);
            }
            try {
                SenderCredentials c = resolveSenderCredentials(sentBy);
                ok.put(key, c);
                return c;
            } catch (Exception e) {
                failed.put(key, e);
                throw e;
            }
        }
    }

    private boolean looksLikeInvalidGrant(Throwable e) {
        return RfiErrors.isInvalidGrant(e);
    }

    /**
     * Automatic-check probe (see RfiReplyAutoCheckService). Asks THIS user's Gmail
     * once for recent incoming mail and returns the subset of {@code watchedThreadIds}
     * that has a message we have not imported yet. Not transactional on purpose — no DB
     * connection is held while Gmail is being called. Never throws: returns null when the
     * probe could not run (caller retries later, the manual Sync Gmail button still reports
     * the real error), otherwise the (possibly empty) set of threads with new mail.
     */
    public Set<String> findThreadsWithNewMail(String username, long afterEpochSeconds, Set<String> watchedThreadIds) {
        Set<String> result = new LinkedHashSet<>();
        try {
            SenderCredentials creds = resolveSenderCredentials(username);
            List<GmailEmailService.MessageRef> refs = emailService.listRecentIncomingRefs(
                    creds.refreshToken, creds.clientId, creds.clientSecret, afterEpochSeconds, 500);

            // Only refs in a watched thread matter; check them against the DB with ONE query.
            List<GmailEmailService.MessageRef> relevant = new ArrayList<>();
            Set<String> ids = new LinkedHashSet<>();
            for (GmailEmailService.MessageRef ref : refs) {
                if (ref.threadId() != null && watchedThreadIds.contains(ref.threadId()) && ref.messageId() != null) {
                    relevant.add(ref);
                    ids.add(ref.messageId());
                }
            }
            Set<String> alreadyStored = ids.isEmpty()
                    ? new HashSet<>()
                    : new HashSet<>(emailMessageRepository.findExistingGmailMessageIds(ids));
            for (GmailEmailService.MessageRef ref : relevant) {
                if (!alreadyStored.contains(ref.messageId())) {
                    result.add(ref.threadId());
                }
            }
        } catch (Exception e) {
            log.warn("Auto reply check could not run for {}: {}", username, e.getMessage());
            if (looksLikeInvalidGrant(e)) {
                try {
                    userRepository.findByUsername(username.trim())
                            .ifPresent(u -> rfiSettingsService.markTokenAsInvalid(u.getId()));
                } catch (Exception ignored) {
                    // best effort — same handling as a failed manual sync
                }
            }
            return null;
        }
        return result;
    }

    /** Manually triggered sync for a single RFI ("Sync Gmail" button on the RFI detail view). Deep search on. */
    public RfiSyncResultDto syncRfi(Long rfiId) {
        return syncRfi(rfiId, true);
    }

    /**
     * @param deepSearch true = also look for a reply that Gmail put into a different thread
     *                   (one extra Gmail call). The automatic check passes false.
     */
    public RfiSyncResultDto syncRfi(Long rfiId, boolean deepSearch) {
        Rfi rfi = rfiRepository.findById(rfiId)
                .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));
        return syncOne(rfi, deepSearch, null);
    }

    /**
     * Syncs the open RFIs of a project for ONE caller ("Sync all" on the RFI History tab).
     *  - CLOSED / CANCELLED RFIs are skipped
     *  - RFIs the caller is not a participant of (not To / CC / sender) are skipped - the sync runs
     *    against the RFI sender's Gmail mailbox, so it is not something an outsider may trigger
     *  - at most app.rfi.sync-all.max RFIs per call (default 50)
     */
    public List<RfiSyncResultDto> syncAllForProject(String projectName, String username) {
        List<Rfi> rfis = rfiRepository.findActiveByProjectName(projectName, SYNC_ALL_SKIPPED);
        // Fills in canModify for this caller (one user lookup for the whole list).
        rfiAccessService.annotate(rfis, username);

        // Which RFIs will really be synced (same rules as before: caller may modify it, first N only).
        List<Rfi> todo = new ArrayList<>();
        for (Rfi rfi : rfis) {
            if (!rfi.isCanModify()) {
                continue;
            }
            if (todo.size() >= syncAllMax) {
                log.info("Sync all for project '{}' stopped at {} RFIs (app.rfi.sync-all.max)", projectName, syncAllMax);
                break;
            }
            todo.add(rfi);
        }

        CredentialsCache creds = new CredentialsCache();
        List<RfiSyncResultDto> results = new ArrayList<>(todo.size());
        if (syncAllParallel <= 1 || todo.size() <= 1) {
            for (Rfi rfi : todo) {
                results.add(syncOne(rfi, false, creds));
            }
            return results;
        }

        // Gmail calls overlap; the results are still returned in the original (oldest-first) order.
        // syncOne never throws (it reports problems in the result), and each message is saved in its own
        // short transaction, so the workers do not interfere with each other.
        ExecutorService pool = syncPool();
        List<CompletableFuture<RfiSyncResultDto>> futures = new ArrayList<>(todo.size());
        for (Rfi rfi : todo) {
            futures.add(CompletableFuture.supplyAsync(() -> syncOne(rfi, false, creds), pool));
        }
        for (int i = 0; i < futures.size(); i++) {
            Rfi rfi = todo.get(i);
            try {
                results.add(futures.get(i).join());
            } catch (Exception e) {
                log.warn("Gmail sync worker failed for RFI {} (id={}): {}", rfi.getRfiNumber(), rfi.getId(), e.getMessage());
                results.add(new RfiSyncResultDto(rfi.getId(), rfi.getRfiNumber(), false, 0,
                        "Could not read this RFI's Gmail thread right now. Please try again.", rfi));
            }
        }
        return results;
    }

    // ── Internals ────────────────────────────────────────────────────────

    private RfiSyncResultDto syncOne(Rfi rfi, boolean deepSearch, CredentialsCache credsCache) {
        try {
            // ── Phase 1: Gmail only. No transaction is open here. ──────────────────────────
            SenderCredentials creds = credsCache != null
                    ? credsCache.get(rfi.getSentBy())
                    : resolveSenderCredentials(rfi.getSentBy());

            String subject = rfi.getGeneratedEmailSubject();
            boolean hasSubject = subject != null && !subject.isBlank();
            boolean hasThread = rfi.getGmailThreadId() != null && !rfi.getGmailThreadId().isBlank();

            Set<String> candidateThreadIds = new LinkedHashSet<>();
            String threadToAdopt = null;
            if (hasThread) {
                candidateThreadIds.add(rfi.getGmailThreadId());
                if (deepSearch && hasSubject) {
                    candidateThreadIds.addAll(emailService.searchThreadIdsBySubject(
                            subject, creds.refreshToken, creds.clientId, creds.clientSecret));
                }
            } else if (hasSubject) {
                List<String> found = emailService.searchThreadIdsBySubject(
                        subject, creds.refreshToken, creds.clientId, creds.clientSecret);
                if (found.size() == 1) {
                    threadToAdopt = found.get(0);
                } else if (found.size() > 1) {
                    log.warn("RFI {} ({}): subject search matched {} Gmail threads; not adopting any as the thread id.",
                            rfi.getRfiNumber(), rfi.getProjectName(), found.size());
                }
                candidateThreadIds.addAll(found);
            }

            if (candidateThreadIds.isEmpty()) {
                // Nothing to sync yet (no thread known) — not an error, just a no-op.
                return new RfiSyncResultDto(rfi.getId(), rfi.getRfiNumber(), true, 0, null, rfi);
            }

            List<GmailFetchedMessage> fetched = new ArrayList<>();
            for (String threadId : candidateThreadIds) {
                fetched.addAll(emailService.fetchThreadMessages(
                        threadId, creds.refreshToken, creds.clientId, creds.clientSecret));
            }
            fetched.sort(Comparator.comparing(GmailFetchedMessage::getMessageDate,
                    Comparator.nullsFirst(Comparator.naturalOrder())));

            // ONE query: which of these Gmail ids are already stored?
            Set<String> ids = new LinkedHashSet<>();
            for (GmailFetchedMessage m : fetched) {
                if (m.getGmailMessageId() != null) {
                    ids.add(m.getGmailMessageId());
                }
            }
            Set<String> alreadyStored = ids.isEmpty()
                    ? new HashSet<>()
                    : new HashSet<>(emailMessageRepository.findExistingGmailMessageIds(ids));

            // ── Phase 2: short transactions. ───────────────────────────────────────────────
            if (threadToAdopt != null) {
                adoptThreadId(rfi.getId(), threadToAdopt);
            }

            int newCount = 0;
            Set<String> seenInThisRun = new HashSet<>();
            for (GmailFetchedMessage msg : fetched) {
                if (msg.getGmailMessageId() == null
                        || alreadyStored.contains(msg.getGmailMessageId())
                        || !seenInThisRun.add(msg.getGmailMessageId())) {
                    continue; // already imported by an earlier sync (or listed twice by two threads)
                }
                if (importMessage(rfi.getId(), msg, creds, true, false)) {
                    newCount++;
                }
            }

            // Fresh copy for the response (status / thread id / responseReceivedAt may have changed).
            Rfi updated = newCount > 0 || threadToAdopt != null
                    ? rfiRepository.findById(rfi.getId()).orElse(rfi)
                    : rfi;
            return new RfiSyncResultDto(rfi.getId(), rfi.getRfiNumber(), true, newCount, null, updated);
        } catch (Exception e) {
            log.warn("Gmail sync failed for RFI {} (id={}, sentBy={}): {}",
                    rfi.getRfiNumber(), rfi.getId(), rfi.getSentBy(), e.getMessage());

            String errorMessage = friendlySyncError(e);
            if (looksLikeInvalidGrant(e)) {
                // Flip THIS user's token to invalid (never a global flag) so the RFI Settings
                // screen can surface "reconnect Gmail" for them specifically.
                try {
                    if (rfi.getSentBy() != null) {
                        User user = userRepository.findByUsername(rfi.getSentBy().trim()).orElse(null);
                        if (user != null) {
                            rfiSettingsService.markTokenAsInvalid(user.getId());
                        }
                    }
                } catch (Exception markFailure) {
                    log.warn("Could not mark token invalid for RFI {}: {}", rfi.getRfiNumber(), markFailure.getMessage());
                }
                errorMessage = (rfi.getSentBy() != null ? rfi.getSentBy().trim() : "This user")
                        + "'s Gmail connection expired. They need to reconnect Gmail in RFI Settings "
                        + "(per account - other users are not affected).";
            }
            return new RfiSyncResultDto(rfi.getId(), rfi.getRfiNumber(), false, 0, errorMessage, rfi);
        }
    }

    /** Messages written by our own checks (missing sender, not connected...) are already user-friendly; raw errors are not. */
    private static String friendlySyncError(Exception e) {
        String m = e.getMessage();
        boolean ours = m != null && (m.startsWith("This RFI has no recorded sender")
                || m.contains("needs to (re)connect Gmail")
                || m.startsWith("No account found for"));
        return ours ? m : "Could not read this RFI's Gmail thread right now. Please try again.";
    }

    private void adoptThreadId(Long rfiId, String threadId) {
        tx().executeWithoutResult(status -> {
            Rfi managed = rfiRepository.findById(rfiId).orElse(null);
            if (managed != null && (managed.getGmailThreadId() == null || managed.getGmailThreadId().isBlank())) {
                managed.setGmailThreadId(threadId);
                rfiRepository.save(managed);
            }
        });
    }

    /**
     * Saves ONE message (+ its attachment pointers) and applies its status effect, in its own short
     * transaction. Returns false when the message was skipped (already stored / duplicate).
     */
    /**
     * Imports a mail the user picked in "Link from Inbox" (see RfiInboxLinkService).
     *
     * Same single code path as a normal sync (dedupe, direction, attachment POINTERS only, status
     * effect, notification), with ONE difference: the RFI's own Gmail thread id is NOT replaced.
     * The picked mail usually sits in a different Gmail thread (that is exactly why it has to be
     * linked by hand); the RFI keeps its original thread so "Resubmit / Reply" continue in it and
     * the Gmail thread ids of two different mailboxes are never mixed up.
     *
     * @param userId       account whose mailbox the message was read from
     * @param username     same account's username (stored on the attachment pointers so the file is
     *                     later streamed from the right mailbox)
     * @param mailboxEmail that account's Gmail address (decides INCOMING / OUTGOING)
     * @return true when the message was stored, false when it was skipped (duplicate)
     */
    public boolean importLinkedMessage(Long rfiId, GmailFetchedMessage msg, Long userId, String username, String mailboxEmail) {
        SenderCredentials creds = new SenderCredentials(userId, username, null, null, null, mailboxEmail);
        // manualLink = true: a person picked this mail on purpose, so a sender who is not on To/CC
        // (e.g. the client wrote from another address) still counts as a client reply.
        return importMessage(rfiId, msg, creds, false, true);
    }

    /**
     * @param adoptThread true (normal sync) = an incoming mail that sits in another Gmail thread
     *                    makes that thread the RFI's thread; false (manual link) = keep the RFI's thread.
     * @param manualLink  true = the mail was linked by hand (drag and drop from the Inbox tab / Link from
     *                    Inbox). A sender who is NOT on To/CC is then treated like a To participant for the
     *                    status, because the person deliberately attached it as the client's answer.
     */
    private boolean importMessage(Long rfiId, GmailFetchedMessage msg, SenderCredentials creds,
                                  boolean adoptThread, boolean manualLink) {
        try {
            Boolean imported = tx().execute(status -> {
                // Row lock: waits for any other change to this RFI (manual status change, reply) to
                // finish and then reads the newest data, so two changes can never overwrite each other.
                Rfi rfi = rfiRepository.findByIdForUpdate(rfiId).orElse(null);
                if (rfi == null) {
                    return Boolean.FALSE;
                }

                // A reply a CC person sent from the app was already stored when they sent it
                // (their Gmail id differs from the one in this mailbox, the Message-ID does not).
                if (msg.getRfcMessageId() != null
                        && emailMessageRepository.existsByRfiIdAndRfcMessageId(rfiId, msg.getRfcMessageId())) {
                    return Boolean.FALSE;
                }

                // The From header is usually "Name <a@b.com>", so compare plain addresses.
                String ourNormalized = RfiAccessService.normalizeEmail(creds.fromEmail);
                String msgFromNormalized = RfiAccessService.normalizeEmail(msg.getFromAddress());
                RfiEmailDirection direction =
                        (ourNormalized != null && ourNormalized.equals(msgFromNormalized))
                        ? RfiEmailDirection.OUTGOING
                        : RfiEmailDirection.INCOMING;

                // FIX: the RFI's thread is switched ONLY when the mail comes from somebody on this RFI's
                // To / CC list AND Gmail verified the sender. Before, any mail with the same subject
                // (a forward, a stranger, a look-alike) could move the RFI to a different thread, and
                // later Resubmit / Reply emails would then go into the wrong conversation.
                // The mail itself is still saved on the timeline either way (nothing is lost).
                if (adoptThread
                        && direction == RfiEmailDirection.INCOMING
                        && msg.getGmailThreadId() != null
                        && !msg.getGmailThreadId().equals(rfi.getGmailThreadId())) {
                    RfiParticipantRole senderRole = rfiAccessService.roleOfEmail(rfi, msgFromNormalized);
                    boolean senderOnToOrCc = senderRole == RfiParticipantRole.TO
                            || senderRole == RfiParticipantRole.CC;
                    boolean senderVerified = !requireAuthenticatedReply
                            || Boolean.TRUE.equals(msg.getAuthenticatedSender());
                    if (senderOnToOrCc && senderVerified) {
                        // The reply landed in a Gmail thread different from the one we tracked at send
                        // time. Adopt the thread the actual reply is in so future syncs find it directly.
                        rfi.setGmailThreadId(msg.getGmailThreadId());
                    } else {
                        log.warn("RFI {}: mail from {} sits in another Gmail thread but was NOT adopted as the RFI's "
                                + "thread (sender not on To/CC or not verified). It is kept on the timeline only.",
                                rfi.getRfiNumber(), msgFromNormalized);
                    }
                }

                RfiEmailMessage entity = new RfiEmailMessage();
                entity.setRfi(rfi);
                entity.setDirection(direction);
                entity.setGmailMessageId(msg.getGmailMessageId());
                entity.setGmailThreadId(msg.getGmailThreadId());
                entity.setInReplyTo(msg.getInReplyTo());
                entity.setReferences(msg.getReferences());
                entity.setFromAddress(msg.getFromAddress());
                entity.setToAddress(msg.getToAddress());
                entity.setCcAddress(msg.getCcAddress());
                entity.setRfcMessageId(msg.getRfcMessageId());
                entity.setSubject(msg.getSubject());
                entity.setBodyText(msg.getBodyText());
                entity.setSnippet(msg.getSnippet());
                entity.setMessageDate(msg.getMessageDate() != null ? msg.getMessageDate() : LocalDateTime.now());
                entity.setAttachments(recordAttachments(msg, rfi.getSentBy(), creds));

                // Flush now so a duplicate key surfaces HERE (and rolls back only this message).
                emailMessageRepository.saveAndFlush(entity);

                if (direction == RfiEmailDirection.INCOMING) {
                    applyIncomingReplyEffects(rfi, msg, manualLink);
                }
                rfiRepository.save(rfi);
                return Boolean.TRUE;
            });
            return Boolean.TRUE.equals(imported);
        } catch (DataIntegrityViolationException raceLostToAnotherSync) {
            log.debug("Message {} was imported by a parallel sync - skipped", msg.getGmailMessageId());
            return false;
        }
    }

    /**
     * Records the files of one Gmail message WITHOUT downloading them: only a small pointer row is
     * saved (message id + part id + attachment id + whose mailbox). When someone clicks View /
     * Download, AttachmentController streams the file from the Gmail thread on demand.
     */
    private List<Attachment> recordAttachments(GmailFetchedMessage msg, String uploadedBy, SenderCredentials creds) {
        List<Attachment> result = new ArrayList<>();
        for (GmailFetchedAttachment att : msg.getAttachments()) {
            try {
                Attachment saved = fileStorageService.storeGmailReference(
                        att.getFilename(), att.getMimeType(), att.getSize(),
                        uploadedBy != null ? uploadedBy : "gmail-sync",
                        msg.getGmailMessageId(), att.getGmailAttachmentId(), att.getPartId(),
                        creds.username);
                result.add(saved);
            } catch (Exception e) {
                // Don't fail the whole reply just because one attachment couldn't be recorded.
                log.warn("Failed to record attachment '{}' on Gmail message {}: {}",
                        att.getFilename(), msg.getGmailMessageId(), e.getMessage());
            }
        }
        return result;
    }

    /**
     * Applies an inbound email to the RFI's global status.
     *
     * The sender's address is checked against the RFI's To and CC lists:
     *   - not on either list  -> synced automatically: kept in the timeline (already saved) but it can
     *                            NOT change the status (read-only rule).
     *                            Linked BY HAND (drag and drop): the client probably wrote from another
     *                            address, so it counts like a TO reply -> RESPONSE_RECEIVED (or
     *                            RESUBMITTED when marked as a resubmission), as long as the RFI is open.
     *   - CC participant      -> RESUBMITTED
     *   - TO participant      -> RESPONSE_RECEIVED, or RESUBMITTED when the email is
     *                            marked as a resubmission ([Resubmit] in the subject,
     *                            or the word "resubmit" in the first line)
     *
     * A client reply to a CLOSED or CANCELLED RFI moves it to Response Received (the history keeps what it was
     * before). Drafts are never moved, and an internal RFI still in its review steps is moved only by the workflow.
     * This NEVER sets CLOSED.
     */
    private void applyIncomingReplyEffects(Rfi rfi, GmailFetchedMessage msg, boolean manualLink) {
        String senderEmail = RfiAccessService.normalizeEmail(msg.getFromAddress());
        RfiParticipantRole role = rfiAccessService.roleOfEmail(rfi, senderEmail);

        // SECURITY: the From line of an email can be forged. An email that Gmail could not verify
        // (see GmailEmailService#isSenderAuthenticated) is still stored on the timeline, but it must
        // not change the status on its own. A person who linked it by hand has vouched for it.
        if (!manualLink && requireAuthenticatedReply && !Boolean.TRUE.equals(msg.getAuthenticatedSender())) {
            log.warn("RFI {}: email from {} ignored for status - Gmail could not verify the sender (possible forged From)",
                    rfi.getRfiNumber(), senderEmail);
            return;
        }

        // FIX: the sender is told about a reply ONLY after the From address passed the verification above,
        // so a forged / unverified email can no longer trigger a "Reply received" notification.
        // Tell the person who SENT the RFI that a reply arrived (they are usually not on To/CC).
        try {
            String rfiSender = rfi.getSentBy();
            if (rfiSender != null && !rfiSender.isBlank()
                    && rfiAccessService.roleOfUser(rfi, rfiSender) == RfiParticipantRole.SENDER) {
                final String notifyTo = rfiSender;
                final String title = "Reply received on " + rfi.getRfiNumber();
                final String text = "A reply was received on RFI " + rfi.getRfiNumber() + " (" + rfi.getProjectName()
                        + ") from " + (senderEmail != null ? senderEmail : "the recipient") + ".";
                // After commit, so the browser reloads the already-updated status.
                runAfterCommit(() -> rfiCcNotificationService.notifyUsername(notifyTo, null, title, text));
            }
        } catch (Exception e) {
            log.warn("Could not notify the sender of RFI {} about a reply: {}", rfi.getRfiNumber(), e.getMessage());
        }

        // roleOfEmail only returns TO/CC/VIEWER (never SENDER), so the sender's own
        // outgoing emails in the thread never trigger an automatic status change.
        // Sender is not on To/CC. A person who dragged this mail onto the RFI has vouched for it: handle it as a TO
        // reply. An AUTOMATIC sync accepts it only when it is really part of this RFI's own Gmail conversation, Gmail
        // verified the sender, and the sender is not one of our own employees (B6: e.g. a colleague of the client
        // who answers the thread from another address). Anything else stays on the timeline only.
        boolean unlistedSender = role == null || !role.canModify();
        boolean acceptedFromThread = false;
        if (unlistedSender && !manualLink) {
            acceptedFromThread = senderEmail != null
                    && Boolean.TRUE.equals(msg.getAuthenticatedSender())
                    && msg.getGmailThreadId() != null
                    && msg.getGmailThreadId().equals(rfi.getGmailThreadId())
                    && emailAliasService.findUserByAnyEmail(senderEmail).isEmpty()
                    && !senderEmail.equals(RfiAccessService.normalizeEmail(rfi.getSenderEmail()));
            if (!acceptedFromThread) {
                log.info("RFI {}: email ignored for status - sender is not on the To/CC list",
                        rfi.getRfiNumber());
                return;
            }
        }
        final RfiParticipantRole effectiveRole = unlistedSender ? RfiParticipantRole.TO : role;

        // B8: while an internal RFI is still inside the team's review steps (Checker / Owner), only the workflow
        // buttons move it. A plain Gmail reply from the Checker must not change the status behind the workflow's back.
        if (rfi.getTeamType() == RfiTeamType.INTERNAL
                && rfi.getInternalStage() != null
                && rfi.getInternalStage() != RfiInternalStage.DISPATCHED) {
            log.info("RFI {}: email kept on the timeline only - the internal workflow step ({}) decides the status",
                    rfi.getRfiNumber(), rfi.getInternalStage());
            return;
        }

        LocalDateTime replyTimestamp = msg.getMessageDate() != null ? msg.getMessageDate() : LocalDateTime.now();
        if (rfi.getResponseReceivedAt() == null || replyTimestamp.isAfter(rfi.getResponseReceivedAt())) {
            rfi.setResponseReceivedAt(replyTimestamp);
        }

        if (AUTO_TRANSITION_BLOCKED.contains(rfi.getStatus())) {
            return;
        }

        // B2: an email older than the last change a person made in the app must not undo that change
        // (e.g. an old reply imported late, after the team already resubmitted or closed the RFI).
        // An email the user linked by hand is their own explicit decision and is not held back.
        if (!manualLink) {
            LocalDateTime lastAppChange = statusHistoryRepository
                    .findFirstByRfiIdAndSourceOrderByChangedAtDesc(rfi.getId(), RfiActionSource.APP)
                    .map(h -> h.getChangedAt())
                    .orElse(null);
            if (lastAppChange != null && !replyTimestamp.isAfter(lastAppChange)) {
                log.info("RFI {}: email from {} is older than the last status change made in the app - status left as it is",
                        rfi.getRfiNumber(), senderEmail);
                return;
            }
        }

        boolean explicitResubmit = RfiStatusPolicy.isExplicitResubmit(msg.getSubject(), msg.getBodyText());
        final RfiStatus before = rfi.getStatus();
        final boolean wasFinished = before == RfiStatus.CLOSED || before == RfiStatus.CANCELLED;
        // B12: a client who writes back after the RFI was Closed / Cancelled: it becomes "Response Received".
        RfiStatus target = wasFinished
                ? RfiStatus.RESPONSE_RECEIVED
                : RfiStatusPolicy.statusForReply(effectiveRole, explicitResubmit);

        String note;
        if (wasFinished) {
            note = "This RFI was " + before + ", but a reply arrived from " + senderEmail + " (sent "
                    + replyTimestamp + "), so its status is now Response Received. It was NOT closed automatically.";
        } else if (acceptedFromThread) {
            note = "Status set automatically from an email in this RFI's Gmail conversation, sent from " + senderEmail
                    + ", who is not on the To/CC list (the client may have replied from another address)"
                    + (explicitResubmit ? ", marked as a resubmission" : "")
                    + ". The RFI was NOT closed automatically.";
        } else if (unlistedSender) {
            note = "Status set from an email linked manually from the Inbox. It was sent from " + senderEmail
                    + ", which is not on this RFI's To/CC list (the client may have replied from another address)"
                    + (explicitResubmit ? ", marked as a resubmission" : "")
                    + ". The RFI was NOT closed automatically.";
        } else {
            note = "Status set automatically from an email sent by a " + role + " participant ("
                    + senderEmail + ")" + (explicitResubmit ? ", marked as a resubmission" : "")
                    + ". The RFI was NOT closed automatically.";
        }
        // Stamped with the email's own date, so the status change sits right after that email on the timeline.
        rfiStatusTransitionService.transition(
                rfi, target, senderEmail, unlistedSender ? null : role, RfiActionSource.EMAIL,
                note, false, null, replyTimestamp);
    }

    /** Runs the task once the surrounding transaction has committed (or right away if there is none). */
    private static void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        task.run();
                    } catch (Exception e) {
                        log.warn("RFI notification after commit failed: {}", e.getMessage());
                    }
                }
            });
        } else {
            try {
                task.run();
            } catch (Exception e) {
                log.warn("RFI notification failed: {}", e.getMessage());
            }
        }
    }
}