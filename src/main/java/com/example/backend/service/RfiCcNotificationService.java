package com.example.backend.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.annotation.PostConstruct;

import com.example.backend.entity.Notification;
import com.example.backend.entity.User;
import com.example.backend.repository.NotificationRepository;
import com.example.backend.repository.UserRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * RfiCcNotificationService.java
 * ---------------------------------------------------------------------
 * Whoever is CC'd on an RFI is "in the loop" on it — this gives them a
 * real in-app/push notification (bell icon + FCM push, same mechanism
 * as leave/permission requests — see PermissionController) for every
 * update on that RFI: created, resubmitted, reopened, manually
 * re-statused, or a reply comes in via Gmail sync. That's in ADDITION
 * to the actual CC'd email, which already goes out separately.
 *
 * Only CC addresses that match a registered employee (User.email) can
 * get one of these — most CCs are external clients/consultants with no
 * account to notify, and they already have the email itself. An
 * employee who is NOT CC'd never gets one of these notifications; they
 * can still see the RFI (and every status change) in the project's RFI
 * list / timeline, they just don't get proactively pushed to — that's
 * the "history, not updates" distinction. Nothing needs to change to
 * keep that true: this service is the only thing that ever creates an
 * RFI_UPDATE notification, and it's only ever called with the RFI's CC
 * list.
 *
 * FIX ("Transaction silently rolled back because it has been marked as
 * rollback-only"): the notification used to be saved inside one big
 * @Transactional(REQUIRES_NEW) method that CAUGHT the save's exception itself.
 * Spring had already marked that transaction rollback-only by then, so the
 * commit at the end threw UnexpectedRollbackException and the real database
 * error was hidden. Now:
 *   - every notification is saved in its OWN tiny transaction (TransactionTemplate), and the
 *     exception is handled OUTSIDE it, so one failed notification can never poison anything else;
 *   - the real database error (most specific cause) is logged;
 *   - if the first save fails, it is retried ONCE with plain-ASCII text cut to 250 chars (a database column with a
 *     limited character set rejects emoji / special characters), so the person is still notified;
 *   - the websocket / push message is sent only AFTER the row is committed.
 * ---------------------------------------------------------------------
 */
@Service
@Slf4j
public class RfiCcNotificationService {

    /** Notification.type used for every RFI update — see NotificationController#MODULE_TYPES. */
    public static final String NOTIFICATION_TYPE = "RFI_UPDATE";

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private NotificationRepository notificationRepository;

    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    @Autowired
    private FcmService fcmService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /** One short, independent transaction per notification row. */
    private TransactionTemplate isolatedTx;

    /**
     * Length of the retry text. Notification.content is TEXT in the entity, but a database created by an older
     * version may still have it as VARCHAR(255) (RfiStartupMigrationRunner widens it at startup). The retry stays
     * under 255 so it also works on such a column.
     */
    private static final int RETRY_MAX_CHARS = 250;

    @PostConstruct
    void initTransactionTemplate() {
        TransactionTemplate t = new TransactionTemplate(transactionManager);
        t.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.isolatedTx = t;
    }

    /**
     * Notifies every CC'd employee of an RFI event. Best-effort and never
     * throws — a failed notification should never undo/fail the RFI
     * action (send, resubmit, status change, sync) that triggered it.
     *
     * @param ccEmails the RFI's current CC list (may be null/empty)
     * @param actingUsername whoever performed the action (skipped so people
     *                       don't get notified about their own action); pass
     *                       null for system-triggered events like Gmail sync
     * @param pushTitle short FCM push title (e.g. "RFI #003 resubmitted")
     * @param content   full notification text, shown in the bell dropdown
     */
    public void notifyCcEmployees(List<String> ccEmails, String actingUsername, String pushTitle, String content) {
        if (ccEmails == null || ccEmails.isEmpty()) {
            return;
        }

        // De-dupe case-insensitively so one employee CC'd via two different
        // casings of the same address doesn't get two notifications.
        Set<String> seen = new LinkedHashSet<>();
        for (String rawCc : ccEmails) {
            if (rawCc == null || rawCc.isBlank()) {
                continue;
            }
            String trimmed = rawCc.trim();
            if (!seen.add(trimmed.toLowerCase())) {
                continue;
            }

            try {
                userRepository.findFirstByEmailIgnoreCase(trimmed).ifPresent(user ->
                        notifyOne(user, actingUsername, pushTitle, content));
            } catch (Exception e) {
                log.warn("Failed to notify CC'd employee for RFI update ({}): {}", trimmed, e.getMessage());
            }
        }
    }

    /**
     * Notifies ONE specific user by username (used for the person who SENT the RFI,
     * who is usually not on its To/CC list). Best-effort, never throws.
     */
    public void notifyUsername(String username, String actingUsername, String pushTitle, String content) {
        if (username == null || username.isBlank()) {
            return;
        }
        try {
            userRepository.findByUsername(username.trim()).ifPresent(user ->
                    notifyOne(user, actingUsername, pushTitle, content));
        } catch (Exception e) {
            log.warn("Failed to notify RFI sender {}: {}", username, e.getMessage());
        }
    }

    private void notifyOne(User user, String actingUsername, String pushTitle, String content) {
        if (actingUsername != null && actingUsername.equalsIgnoreCase(user.getUsername())) {
            return; // don't notify someone about their own action
        }

        Notification saved = saveIsolated(user.getUsername(), actingUsername, content);
        if (saved == null) {
            return;   // already logged; the RFI action that triggered this is never affected
        }

        // Pushed only now: the row is committed, so a quick reload of the bell finds it.
        try {
            messagingTemplate.convertAndSendToUser(user.getUsername(), "/queue/notifications", saved);
        } catch (Exception e) {
            log.warn("Failed to push RFI notification over websocket to {}: {}", user.getUsername(), e.getMessage());
        }
        try {
            fcmService.sendNotificationToUser(user.getUsername(), actingUsername, pushTitle, content, null);
        } catch (Exception e) {
            log.warn("Failed to send FCM RFI notification to {}: {}", user.getUsername(), e.getMessage());
        }
    }

    /**
     * Saves ONE notification in its own transaction. The exception is caught here, OUTSIDE the transaction,
     * so it can never leave a "rollback-only" transaction behind. On a database error it is retried once with
     * plain-ASCII text. Returns the saved row, or null when it could not be saved (logged).
     */
    private Notification saveIsolated(String targetUsername, String actingUsername, String content) {
        try {
            return isolatedTx.execute(status -> notificationRepository.save(build(targetUsername, actingUsername, content)));
        } catch (Exception first) {
            log.warn("RFI notification for {} could not be saved ({}). Retrying once with plain text. Cause: {}",
                    targetUsername, first.getClass().getSimpleName(), rootMessage(first));
        }
        try {
            return isolatedTx.execute(status ->
                    notificationRepository.save(build(targetUsername, actingUsername, asciiSafe(content))));
        } catch (Exception second) {
            log.error("RFI notification for {} was NOT saved, even as plain text. Cause: {}",
                    targetUsername, rootMessage(second));
            return null;
        }
    }

    private static Notification build(String targetUsername, String actingUsername, String content) {
        Notification notif = new Notification();
        notif.setTargetUsername(targetUsername);
        notif.setSenderUsername(actingUsername);
        notif.setContent(content);
        notif.setType(NOTIFICATION_TYPE);
        return notif;
    }

    /** Keeps tab / newline / printable ASCII; every other character becomes "?"; capped in length. */
    private static String asciiSafe(String text) {
        String t = text == null ? "" : text.replaceAll("[^\\x09\\x0A\\x0D\\x20-\\x7E]", "?");
        return t.length() > RETRY_MAX_CHARS ? t.substring(0, RETRY_MAX_CHARS - 3) + "..." : t;
    }

    /** The innermost cause, i.e. the real database message (not Spring's wrapper text). */
    private static String rootMessage(Throwable e) {
        Throwable root = NestedExceptionUtils.getMostSpecificCause(e);
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }
}