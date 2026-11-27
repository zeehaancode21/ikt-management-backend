package com.example.backend.controller;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.dto.RfiDetailDto;
import com.example.backend.dto.RfiEmailPreviewDto;
import com.example.backend.dto.RfiInboxMessageDto;
import com.example.backend.dto.RfiInboxPageDto;
import com.example.backend.dto.RfiLinkEmailsResultDto;
import com.example.backend.dto.RfiSyncResultDto;
import com.example.backend.dto.RfiTimelineEventDto;
import com.example.backend.entity.ApiResponse;
import com.example.backend.entity.Rfi;
import com.example.backend.entity.RfiDiscipline;
import com.example.backend.entity.RfiPriority;
import com.example.backend.entity.RfiStatus;
import com.example.backend.entity.RfiTeamType;
import com.example.backend.service.RfiAccessService;
import com.example.backend.service.RfiBodySearchService;
import com.example.backend.service.RfiGmailSyncService;
import com.example.backend.service.RfiInboxLinkService;
import com.example.backend.service.RfiErrors;
import com.example.backend.service.RfiService;
import com.example.backend.service.SubmitDeduplicator;

@RestController
@RequestMapping("/api/project-status/{projectName}/rfis")
// CORS is configured once, globally (SecurityConfig#corsConfigurationSource) - no per-controller copy.
public class RfiController {

    @Autowired
    private RfiService rfiService;

    @Autowired
    private RfiGmailSyncService rfiGmailSyncService;

    // "Link from Inbox": browse the caller's own filtered inbox and attach chosen mails to an RFI.
    @Autowired
    private RfiInboxLinkService rfiInboxLinkService;

    // "Search RFIs" with the Body switch on: ids of the RFIs whose emails contain the text.
    @Autowired
    private RfiBodySearchService rfiBodySearchService;

    // Who may act on an RFI (To/CC list). The write routes are already blocked by
    // RfiAccessInterceptor (see WebConfig); this is used here to mark each RFI
    // with participantRole + canModify so the app can hide buttons for view-only users.
    @Autowired
    private RfiAccessService rfiAccessService;

    // Collapses double-submits (double click / client retry) into ONE email send.
    @Autowired
    private SubmitDeduplicator submitDeduplicator;

    private String currentUsername() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }

    /**
     * The display name shown as the sender. The app sends the logged-in username in a friendly
     * form ("john.doe" -> "John Doe"); it is kept only when it really is that user's name
     * (ignoring case, spaces, dots and dashes). Anything else is replaced by the real username,
     * so nobody can send an RFI under somebody else's name. Blank stays null, as before.
     */
    private static String resolveSenderName(String requested, String username) {
        if (requested == null || requested.isBlank()) {
            return null;
        }
        String wanted = requested.toLowerCase().replaceAll("[^a-z0-9]", "");
        String real = username == null ? "" : username.toLowerCase().replaceAll("[^a-z0-9]", "");
        return (!real.isEmpty() && wanted.equals(real)) ? requested.trim() : username;
    }

    private Rfi withAccess(Rfi rfi) {
        return rfiAccessService.annotate(rfi, currentUsername());
    }

    // ── GET /api/project-status/{projectName}/rfis?teamType=INTERNAL&discipline=STRUCTURAL&priority=HIGH ──
    // priority is taken as a String and parsed by RfiPriority.parse so a bad value
    // returns a clear 400 ("Allowed values: LOW, MEDIUM, HIGH, URGENT"); blank = no filter.
    @GetMapping
    public ResponseEntity<ApiResponse<List<Rfi>>> getRfis(
            @PathVariable String projectName,
            @RequestParam(required = false) RfiTeamType teamType,
            @RequestParam(required = false) RfiDiscipline discipline,
            @RequestParam(required = false) String priority) {
        List<Rfi> rfis = rfiService.getRfisByProject(projectName, teamType, discipline, RfiPriority.parse(priority));
        rfiAccessService.annotate(rfis, currentUsername());
        // PERFORMANCE: the list screens never show the email body (it can be up to 20,000 characters per RFI), and
        // the RFI popup loads the full RFI itself (GET .../{id} or .../{id}/detail). Leaving it out makes this
        // response several times smaller = faster download, less memory in the browser and less CPU on the server.
        // The RFIs are detached copies here (no open session), so this never touches the database.
        for (Rfi rfi : rfis) {
            rfi.setEmailBody(null);
        }
        return ResponseEntity.ok(ApiResponse.success(rfis));
    }

    // ── GET /api/project-status/{projectName}/rfis/search-body?q=... ──
    /**
     * "Search RFIs" with the Body switch on: ids of this project's RFIs that have the text in the subject / body of
     * any of their emails. Ids only (tiny answer); read-only, same people as the RFI list itself.
     */
    @GetMapping("/search-body")
    public ResponseEntity<ApiResponse<List<Long>>> searchRfiBodies(
            @PathVariable String projectName,
            @RequestParam("q") String q) {
        try {
            return ResponseEntity.ok(ApiResponse.success(rfiBodySearchService.idsWithText(projectName, q)));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to search inside the emails", e);
        }
    }

    // ── GET /api/project-status/{projectName}/rfis/{id} ──
    // Constrained to digits only so it can never swallow sibling GET routes
    // like /email-preview below (Spring would otherwise try to parse
    // "email-preview" as this Long id, fail, and 400 — which is what made
    // the email-preview fetch silently come back empty).
    @GetMapping("/{id:\\d+}")
    public ResponseEntity<ApiResponse<Rfi>> getRfiById(
            @PathVariable String projectName,
            @PathVariable Long id) {
        rfiAccessService.requireRfiBelongsToProject(id, projectName);
        Rfi rfi = withAccess(rfiService.getRfiById(id));
        return ResponseEntity.ok(ApiResponse.success(rfi));
    }

    // ── GET /api/project-status/{projectName}/rfis/{id}/detail ──
    /**
     * The RFI AND its timeline in ONE call (the "open RFI" popup used to make two requests: GET .../{id} and
     * GET .../{id}/history). Same data, same access rules (read-only, never blocked by the To/CC rule), but one
     * login check, one set of access checks and one network round-trip instead of two, and the RFI is read once.
     */
    @GetMapping("/{id:\\d+}/detail")
    public ResponseEntity<ApiResponse<RfiDetailDto>> getRfiDetail(
            @PathVariable String projectName,
            @PathVariable Long id) {
        Rfi rfi = rfiService.getRfiById(id);
        rfiAccessService.requireRfiInProject(rfi, projectName);
        List<RfiTimelineEventDto> history = rfiService.getRfiHistory(rfi, currentUsername());
        return ResponseEntity.ok(ApiResponse.success(new RfiDetailDto(withAccess(rfi), history)));
    }

    // ── GET /api/project-status/{projectName}/rfis/{id}/history ──
    /**
     * Gets the chronological communication and status history for an RFI.
     * Timeline includes: RFI Created, Email Sent, Reply Received, Status Changes.
     */
    @GetMapping("/{id}/history")
    public ResponseEntity<ApiResponse<List<RfiTimelineEventDto>>> getRfiHistory(
            @PathVariable String projectName,
            @PathVariable Long id) {
        rfiAccessService.requireRfiBelongsToProject(id, projectName);
        List<RfiTimelineEventDto> history = rfiService.getRfiHistory(id, currentUsername());
        return ResponseEntity.ok(ApiResponse.success(history));
    }

    // ── GET /api/project-status/{projectName}/rfis/email-preview?subject=... ──
    /**
     * Read-only preview of the generated email subject + default body for a
     * would-be RFI on this project. Persists nothing and does not consume an
     * RFI number. Used by the "New RFI" form to show the default email body
     * (with an Edit option) before the RFI is actually created/sent.
     */
    @GetMapping("/email-preview")
    public ResponseEntity<ApiResponse<RfiEmailPreviewDto>> previewRfiEmail(
            @PathVariable String projectName,
            @RequestParam(value = "subject", required = false) String subject,
            @RequestParam(value = "startingNumber", required = false) Integer startingNumber,
            @RequestParam(value = "teamType", required = false) com.example.backend.entity.RfiTeamType teamType) {
        RfiEmailPreviewDto preview = rfiService.previewEmail(projectName, subject, startingNumber, teamType);
        return ResponseEntity.ok(ApiResponse.success(preview));
    }

        @PostMapping(consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> createRfi(
            @PathVariable String projectName,
            @RequestParam("discipline") RfiDiscipline discipline,
            @RequestParam("teamType") RfiTeamType teamType,
            @RequestParam(value = "priority", required = false) String priority,
            @RequestParam("subject") String subject,
            @RequestParam(value = "emailBody", required = false) String emailBody,
            @RequestParam("attachment") MultipartFile attachment,
            @RequestParam("senderEmail") String senderEmail,
            @RequestParam(value = "senderName", required = false) String senderName,
            @RequestParam("recipientEmail") String recipientEmail,
            @RequestParam(value = "ccEmails", required = false) String ccEmails,
            @RequestParam(value = "startingNumber", required = false) Integer startingNumber,
            @RequestParam(value = "ownerUsername", required = false) String ownerUsername,
            @RequestParam(value = "draftRoute", required = false, defaultValue = "false") boolean draftRoute,
            // INTERNAL only: true = "Without mail" (stays inside the app), false = "With mail" (one Gmail thread).
            @RequestParam(value = "inAppOnly", required = false, defaultValue = "false") boolean inAppOnly) {
        try {
            final String user = currentUsername();
            // SECURITY: who is sending is decided by the SERVER (the logged-in account), never by the
            // form. The form's senderEmail / senderName were used as Reply-To, stored on the RFI and
            // used to grant "sender" rights, so a forged value could hijack replies or rights.
            // (The app already sends the user's own account email, so normal use is unchanged.)
            final String safeSenderEmail = rfiAccessService.emailOfUser(user);
            if (safeSenderEmail == null || safeSenderEmail.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Your account has no email address. Add it in your profile before sending an RFI.");
            }
            final String safeSenderName = resolveSenderName(senderName, user);
            String dedupeKey = SubmitDeduplicator.key("create", user, projectName, discipline, teamType,
                priority, subject, emailBody, safeSenderEmail, recipientEmail, ccEmails, startingNumber, ownerUsername, draftRoute, inAppOnly,
                SubmitDeduplicator.fileFingerprint(attachment));
            Rfi created = submitDeduplicator.runOnce(dedupeKey, () -> rfiService.createAndSendRfi(
                projectName, discipline, teamType, RfiPriority.parseOrDefault(priority),
                subject, emailBody, attachment,
                safeSenderEmail, safeSenderName, recipientEmail, ccEmails, user, startingNumber, ownerUsername, draftRoute, inAppOnly
            ));
            return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success("RFI " + created.getRfiNumber()
                    + (created.isInAppOnly() ? " created (in-app only, no email sent)"
                        // No id = the email went out but the save is still being retried in the background (R6).
                        : created.getId() == null ? " was sent. It is still being saved and will appear in a moment - do NOT send it again."
                        : " sent successfully"), created));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to send RFI", e);
        }
    }

    // ── POST /api/project-status/{projectName}/rfis/import-old ──
    /**
     * "Add old RFI": adds an RFI that was created BEFORE the project used this app. Only its number, latest
     * status, latest PDF and subject are entered - not its history. It is an INTERNAL RFI tagged "Old RFI". The app
     * never emails for it and has no status buttons for it: its status moves only when emails are added to it
     * from the Inbox.
     * No {id} in the path, so the per-RFI access interceptor lets it through (like the normal create route).
     */
    @PostMapping(value = "/import-old", consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> importOldRfi(
            @PathVariable String projectName,
            @RequestParam("discipline") RfiDiscipline discipline,
            @RequestParam(value = "priority", required = false) String priority,
            @RequestParam("subject") String subject,
            @RequestParam("oldRfiNumber") Integer oldRfiNumber,
            @RequestParam("latestStatus") RfiStatus latestStatus,
            @RequestParam(value = "statusNote", required = false) String statusNote,
            @RequestParam("attachment") MultipartFile attachment,
            // Both optional and in fact ignored: the sender is always the logged-in account (see below).
            @RequestParam(value = "senderEmail", required = false) String senderEmail,
            // No To / CC: nothing is ever sent for an old RFI; its mail is added from the Inbox.
            @RequestParam(value = "senderName", required = false) String senderName) {
        try {
            final String user = currentUsername();
            // SECURITY: same rule as createRfi - the sender is the logged-in account, never what the form says.
            final String safeSenderEmail = rfiAccessService.emailOfUser(user);
            if (safeSenderEmail == null || safeSenderEmail.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Your account has no email address. Add it in your profile before adding an RFI.");
            }
            final String safeSenderName = resolveSenderName(senderName, user);
            String dedupeKey = SubmitDeduplicator.key("import-old", user, projectName, discipline,
                    priority, subject, oldRfiNumber, latestStatus, statusNote, safeSenderEmail,
                    SubmitDeduplicator.fileFingerprint(attachment));
            Rfi created = submitDeduplicator.runOnce(dedupeKey, () -> rfiService.importOldRfi(
                    projectName, discipline, RfiPriority.parseOrDefault(priority), subject, oldRfiNumber,
                    latestStatus, statusNote, attachment, safeSenderEmail, safeSenderName, user));
            return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success("Old RFI " + created.getRfiNumber()
                    + " added. Add emails from your Inbox to move its status.",
                    created));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to add the old RFI", e);
        }
    }

    // ── PUT /api/project-status/{projectName}/rfis/{id}/priority?priority=HIGH ──
    /**
     * Changes an RFI's priority. Same access rule as the other write routes: only people
     * on the RFI's To/CC list (enforced by RfiAccessInterceptor, registered in WebConfig).
     * Returns the updated RFI, including participantRole/canModify for the caller.
     */
    @PutMapping("/{id}/priority")
    public ResponseEntity<ApiResponse<Rfi>> updateRfiPriority(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("priority") String priority) {
        Rfi updated = withAccess(rfiService.updatePriority(id, RfiPriority.parse(priority), currentUsername()));
        return ResponseEntity.ok(ApiResponse.success(
            "RFI " + updated.getRfiNumber() + " priority set to " + updated.getPriority(), updated));
    }

    // ── PUT /api/project-status/{projectName}/rfis/{id}/status ──
    /**
     * Manually updates the status of an RFI.
     * The status change is recorded in the history with a timestamp and user info.
     * This is the ONLY way to manually close/reopen an RFI — automatic transitions
     * (like RESPONSE_RECEIVED when a reply arrives) are handled by the Gmail sync service.
     */
    @PutMapping("/{id}/status")
    public ResponseEntity<ApiResponse<Rfi>> updateRfiStatus(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("status") RfiStatus newStatus,
            @RequestParam(value = "note", required = false) String note,
            // true only from the "add emails from the Inbox" dialog: the one way an OLD RFI's status can be changed
            @RequestParam(value = "viaInbox", required = false, defaultValue = "false") boolean viaInbox,
            // with viaInbox: Gmail ids (comma separated) of the emails added together with this status
            @RequestParam(value = "emailIds", required = false) List<String> emailIds) {
        try {
            Rfi updated = withAccess(rfiService.updateStatus(id, newStatus, note, currentUsername(), viaInbox, emailIds));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + updated.getRfiNumber() + " status updated to " + newStatus, updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to update RFI status", e);
        }
    }

    // ── POST /api/project-status/{projectName}/rfis/{id}/resubmit ──
    /**
     * Sends a follow-up message (+ optional attachments) into the RFI's
     * existing Gmail thread and moves its status to RESUBMITTED, atomically.
     */
    @PostMapping(value = "/{id}/resubmit", consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> resubmitRfi(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("message") String message,
            @RequestParam(value = "attachments", required = false) List<MultipartFile> attachments) {
        try {
            final String user = currentUsername();
            Rfi updated = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("resubmit", user, id, message, SubmitDeduplicator.filesFingerprint(attachments)),
                () -> withAccess(rfiService.resubmitRfi(id, message, attachments, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + updated.getRfiNumber() + " resubmitted", updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to resubmit RFI", e);
        }
    }

    // ── POST /api/project-status/{projectName}/rfis/{id}/reply ──
    /**
     * Replies to an RFI inside its existing Gmail thread. Only people on the RFI's
     * To/CC list can call this (anyone else gets 403 from RfiAccessInterceptor).
     * The global status is set by who replies:
     *   CC replies                  -> RESUBMITTED
     *   TO replies                  -> RESPONSE_RECEIVED
     *   TO replies with resubmit=true -> RESUBMITTED
     */
    @PostMapping(value = "/{id}/reply", consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> replyToRfi(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("message") String message,
            @RequestParam(value = "resubmit", defaultValue = "false") boolean resubmit,
            @RequestParam(value = "attachments", required = false) List<MultipartFile> attachments) {
        try {
            final String user = currentUsername();
            Rfi updated = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("reply", user, id, resubmit, message, SubmitDeduplicator.filesFingerprint(attachments)),
                () -> withAccess(rfiService.replyToRfi(id, message, attachments, resubmit, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + updated.getRfiNumber() + " reply sent - status is now " + updated.getStatus(), updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to reply to RFI", e);
        }
    }

    // ── POST /api/project-status/{projectName}/rfis/{id}/remind ──
    /**
     * "Remind client" on a waiting INTERNAL RFI: sends a short pre-written message into the RFI's existing Gmail
     * thread. The status stays as it is. Only the person who sent the RFI may do this (the service checks it).
     */
    @PostMapping(value = "/{id}/remind", consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> remindRfi(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("message") String message) {
        try {
            final String user = currentUsername();
            Rfi updated = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("remind", user, id, message),
                () -> withAccess(rfiService.remindRfi(id, message, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "Reminder sent on RFI " + updated.getRfiNumber(), updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to send the reminder", e);
        }
    }

    // ── POST /api/project-status/{projectName}/rfis/{id}/reopen ──
    /**
     * Sends a follow-up message (+ optional attachments) into the RFI's
     * existing Gmail thread and moves its status to REOPENED, atomically.
     * Mirrors resubmitRfi's endpoint shape exactly (same fields, same
     * multipart contract) — this route did not exist before, which is why
     * the "Reopen" action in the UI was failing.
     */
    @PostMapping(value = "/{id}/reopen", consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> reopenRfi(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("message") String message,
            @RequestParam(value = "attachments", required = false) List<MultipartFile> attachments) {
        try {
            final String user = currentUsername();
            Rfi updated = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("reopen", user, id, message, SubmitDeduplicator.filesFingerprint(attachments)),
                () -> withAccess(rfiService.reopenRfi(id, message, attachments, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + updated.getRfiNumber() + " reopened", updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to reopen RFI", e);
        }
    }

    // ═══ Internal workflow: Drafter -> Checker -> Owner -> Client ═══
    // All of these sit behind RfiAccessInterceptor (see WebConfig); the service then checks the
    // exact role (Checker / Drafter / Owner), so being "on the RFI" alone is not enough.

    // ── POST .../rfis/{id}/internal/request-revision  (status, note, optional attachments) ──
    /** Checker sends the RFI back to the Drafter with feedback (+ optional files); emailed in the RFI's thread. */
    @PostMapping("/{id}/internal/request-revision")
    public ResponseEntity<ApiResponse<Rfi>> requestInternalRevision(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("status") RfiStatus status,
            @RequestParam("note") String note,
            @RequestParam(value = "attachments", required = false) List<MultipartFile> attachments) {
        try {
            final String user = currentUsername();
            Rfi updated = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("internal-request-revision", user, id, status + "|" + note, SubmitDeduplicator.filesFingerprint(attachments)),
                () -> withAccess(rfiService.requestInternalRevision(id, status, note, attachments, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + updated.getRfiNumber() + " sent back to the Drafter", updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to send the RFI back to the Drafter", e);
        }
    }

    // ── POST .../rfis/{id}/internal/resubmit ──
    /** Drafter sends the revised RFI to the Checker again; status goes back to OPEN. */
    @PostMapping(value = "/{id}/internal/resubmit", consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> resubmitInternalRfi(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("message") String message,
            @RequestParam(value = "attachments", required = false) List<MultipartFile> attachments) {
        try {
            final String user = currentUsername();
            Rfi updated = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("internal-resubmit", user, id, message, SubmitDeduplicator.filesFingerprint(attachments)),
                () -> withAccess(rfiService.resubmitInternalRfi(id, message, attachments, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + updated.getRfiNumber() + " resubmitted to the Checker", updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to resubmit RFI", e);
        }
    }

    // ── POST .../rfis/{id}/internal/approve ──
    /**
     * Checker approves; the same RFI moves on to the Owner (no second record). Returns the RFI.
     * Note and attachments are both optional; when given they are added to the RFI's email thread.
     * Subject / emailBody are optional too: the Checker's update to the email the Owner will send.
     */
    @PostMapping("/{id}/internal/approve")
    public ResponseEntity<ApiResponse<Rfi>> approveInternalRfi(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam(value = "note", required = false) String note,
            @RequestParam(value = "subject", required = false) String subject,
            @RequestParam(value = "emailBody", required = false) String emailBody,
            @RequestParam(value = "attachments", required = false) List<MultipartFile> attachments) {
        try {
            final String user = currentUsername();
            Rfi approved = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("internal-approve", user, id, note + "|" + subject + "|" + emailBody,
                        SubmitDeduplicator.filesFingerprint(attachments)),
                () -> withAccess(rfiService.approveInternalRfi(id, note, subject, emailBody, attachments, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + approved.getRfiNumber() + " approved. It is now waiting for the Owner to send it to the client.", approved));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to approve the RFI", e);
        }
    }

    // ── POST .../rfis/{id}/internal/send-back-to-checker ──
    /** Owner sends the Draft back to the Checker with comments (+ optional files); status goes back to OPEN. */
    @PostMapping(value = "/{id}/internal/send-back-to-checker", consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> sendBackToChecker(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("message") String message,
            @RequestParam(value = "attachments", required = false) List<MultipartFile> attachments) {
        try {
            final String user = currentUsername();
            Rfi updated = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("internal-send-back-to-checker", user, id, message, SubmitDeduplicator.filesFingerprint(attachments)),
                () -> withAccess(rfiService.sendBackToChecker(id, message, attachments, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + updated.getRfiNumber() + " sent back to the Checker", updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to send the RFI back to the Checker", e);
        }
    }

    // ── POST .../rfis/{id}/internal/return-to-creator ──
    /** Owner presses "Resubmit" on a draft: it goes back to the person who created it, with comments (+ optional files). */
    @PostMapping(value = "/{id}/internal/return-to-creator", consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> returnDraftToCreator(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("message") String message,
            @RequestParam(value = "attachments", required = false) List<MultipartFile> attachments) {
        try {
            final String user = currentUsername();
            Rfi updated = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("internal-return-to-creator", user, id, message, SubmitDeduplicator.filesFingerprint(attachments)),
                () -> withAccess(rfiService.returnDraftToCreator(id, message, attachments, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + updated.getRfiNumber() + " returned to its creator for changes", updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to return the draft to its creator", e);
        }
    }

    // ── POST .../rfis/{id}/internal/draft-attachment?attachmentId=... ──
    /** Owner picks which PDF (already on this RFI) is sent to the client with "Approve & Send". */
    @PostMapping("/{id}/internal/draft-attachment")
    public ResponseEntity<ApiResponse<Rfi>> selectDraftAttachment(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("attachmentId") Long attachmentId) {
        try {
            Rfi updated = withAccess(rfiService.selectDraftAttachment(id, attachmentId, currentUsername()));
            return ResponseEntity.ok(ApiResponse.success(
                "The file to send for " + updated.getRfiNumber() + " was changed", updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to choose the file to send", e);
        }
    }

    // ── PUT .../rfis/{id}/draft (multipart) ──
    /** Owner edits the generated external draft (subject, email body, replacement PDF). */
    @PutMapping(value = "/{id}/draft", consumes = "multipart/form-data")
    public ResponseEntity<ApiResponse<Rfi>> updateDraft(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam(value = "subject", required = false) String subject,
            @RequestParam(value = "emailBody", required = false) String emailBody,
            @RequestParam(value = "attachment", required = false) MultipartFile attachment) {
        rfiAccessService.requireRfiBelongsToProject(id, projectName);
        try {
            Rfi updated = withAccess(rfiService.updateDraft(id, subject, emailBody, attachment, currentUsername()));
            return ResponseEntity.ok(ApiResponse.success("Draft " + updated.getRfiNumber() + " saved", updated));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to save the draft", e);
        }
    }

    // ── POST .../rfis/{id}/dispatch?to=...&cc=... ──
    /** Owner sends it to the client. An iRFI converts in place into a live EXTERNAL RFI (status OPEN). */
    @PostMapping("/{id}/dispatch")
    public ResponseEntity<ApiResponse<Rfi>> dispatchDraft(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam("to") String to,
            @RequestParam(value = "cc", required = false) String cc) {
        rfiAccessService.requireRfiBelongsToProject(id, projectName);
        try {
            final String user = currentUsername();
            Rfi sent = submitDeduplicator.runOnce(
                SubmitDeduplicator.key("dispatch", user, id, to, cc),
                () -> withAccess(rfiService.dispatchDraft(id, to, cc, user)));
            return ResponseEntity.ok(ApiResponse.success(
                "RFI " + sent.getRfiNumber() + " sent to the client", sent));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to send the RFI to the client", e);
        }
    }

    // ── POST /api/project-status/{projectName}/rfis/{id}/sync ──
    /**
     * Manually triggers a Gmail sync for a single RFI.
     * Fetches all messages in the RFI's Gmail thread and imports new replies.
     * Returns the sync result with count of new messages and any errors.
     * Only people on the RFI (To / CC / sender) may call it - enforced by RfiAccessInterceptor.
     */
    @PostMapping("/{id}/sync")
    public ResponseEntity<ApiResponse<RfiSyncResultDto>> syncRfiGmail(
            @PathVariable String projectName,
            @PathVariable Long id) {
        try {
            // A "Without mail" RFI has no Gmail thread: nothing to check, and Gmail is never contacted.
            Rfi current = rfiService.getRfiById(id);
            if (current.isInAppOnly()) {
                RfiSyncResultDto none = new RfiSyncResultDto(current.getId(), current.getRfiNumber(), true, 0, null, current);
                withAccess(current);
                return ResponseEntity.ok(ApiResponse.success(
                    "This RFI is in-app only (no email), so there is nothing to sync. Replies appear here instantly.", none));
            }
            RfiSyncResultDto result = rfiGmailSyncService.syncRfi(id);
            withAccess(result.getUpdatedRfi());
            String message = result.getSuccess()
                ? "Sync successful. " + result.getNewMessagesCount() + " new message(s) imported."
                : "Sync failed: " + result.getErrorMessage();
            return ResponseEntity.ok(ApiResponse.success(message, result));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to sync RFI", e);
        }
    }

    // ── GET /api/project-status/{projectName}/rfis/inbox-emails ──
    /**
     * "Inbox" tab - ONE page of the CALLER's own Gmail inbox for a whole project, filtered to work mail
     * (people on the To / CC list of the RFIs the caller may add mail to) and WITHOUT any mail that is
     * already linked to an RFI or sits in an RFI's thread. Read-only: nothing is stored.
     * Adding a mail to an RFI uses POST .../{id}/inbox-emails/attach.
     */
    @GetMapping("/inbox-emails")
    public ResponseEntity<ApiResponse<RfiInboxPageDto>> listProjectInboxEmails(
            @PathVariable String projectName,
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "days", required = false) Integer days,
            @RequestParam(value = "pageToken", required = false) String pageToken,
            @RequestParam(value = "rfiId", required = false) Long rfiId,
            @RequestParam(value = "body", required = false) Boolean body) {
        try {
            return ResponseEntity.ok(ApiResponse.success(
                rfiInboxLinkService.listProjectInbox(projectName, currentUsername(), scope, q, days, pageToken, rfiId, body)));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to read your inbox", e);
        }
    }

    // ── GET /api/project-status/{projectName}/rfis/inbox-email?messageId=... ──
    /**
     * "Inbox" tab, View window - ONE mail of the CALLER's own Gmail in full (real body, cc, attachment
     * names). The list above only carries Gmail's short snippet. Read-only: nothing is stored.
     */
    @GetMapping("/inbox-email")
    public ResponseEntity<ApiResponse<RfiInboxMessageDto>> readInboxEmail(
            @PathVariable String projectName,
            @RequestParam("messageId") String messageId) {
        try {
            return ResponseEntity.ok(ApiResponse.success(
                rfiInboxLinkService.readMessage(currentUsername(), messageId)));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to read this email", e);
        }
    }

    // ── GET /api/project-status/{projectName}/rfis/{id}/inbox-emails ──
    /**
     * "Link from Inbox" - ONE page of the CALLER's own Gmail inbox, filtered to work mail
     * (default: only people on this RFI's To / CC). Read-only: nothing is stored.
     * GET is not covered by RfiAccessInterceptor, so RfiInboxLinkService itself rejects view-only
     * people and anyone who is not sender / To / CC / Owner of this RFI.
     *
     * scope = PARTICIPANTS (default) | DOMAIN | ANYONE (needs q), q = search text, days = look-back (default 30),
     * pageToken = value of nextPageToken from the previous page.
     */
    @GetMapping("/{id}/inbox-emails")
    public ResponseEntity<ApiResponse<RfiInboxPageDto>> listInboxEmails(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "days", required = false) Integer days,
            @RequestParam(value = "pageToken", required = false) String pageToken) {
        rfiAccessService.requireRfiBelongsToProject(id, projectName);
        try {
            return ResponseEntity.ok(ApiResponse.success(
                rfiInboxLinkService.listInbox(id, currentUsername(), scope, q, days, pageToken)));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to read your inbox", e);
        }
    }

    // ── POST /api/project-status/{projectName}/rfis/{id}/inbox-emails/attach ──
    /**
     * Adds the chosen inbox emails (Gmail message ids from the list above) to this RFI's
     * conversation. Guarded by RfiAccessInterceptor (see WebConfig) AND re-checked in the service.
     */
    @PostMapping("/{id}/inbox-emails/attach")
    public ResponseEntity<ApiResponse<RfiLinkEmailsResultDto>> attachInboxEmails(
            @PathVariable String projectName,
            @PathVariable Long id,
            @RequestBody InboxAttachRequest body) {
        try {
            RfiLinkEmailsResultDto result = rfiInboxLinkService.linkMessages(
                id, currentUsername(), body != null ? body.getMessageIds() : null);
            withAccess(result.getUpdatedRfi());
            String message = result.getLinked() > 0
                ? result.getLinked() + " email(s) added to " + result.getUpdatedRfi().getRfiNumber()
                : "No new emails were added.";
            return ResponseEntity.ok(ApiResponse.success(message, result));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to add the emails to the RFI", e);
        }
    }

    // ── POST /api/project-status/{projectName}/rfis/inbox-emails/dismiss ──
    /**
     * "Inbox" tab, Remove button - hides the chosen mails for good (they are not shown again in any of the
     * three lists). Only the Gmail message ids are stored; the mails stay in Gmail. Blocked for view-only
     * people by RfiModuleAccessInterceptor (every non-GET request) and re-checked in the service.
     */
    @PostMapping("/inbox-emails/dismiss")
    public ResponseEntity<ApiResponse<Integer>> dismissInboxEmails(
            @PathVariable String projectName,
            @RequestBody InboxAttachRequest body) {
        try {
            int removed = rfiInboxLinkService.dismissMessages(currentUsername(), body != null ? body.getMessageIds() : null);
            return ResponseEntity.ok(ApiResponse.success(removed + " email(s) removed from the Inbox", removed));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to remove the emails", e);
        }
    }

    /** Body of POST .../inbox-emails/attach. */
    public static class InboxAttachRequest {
        private List<String> messageIds;

        public List<String> getMessageIds() {
            return messageIds;
        }

        public void setMessageIds(List<String> messageIds) {
            this.messageIds = messageIds;
        }
    }

    // ── POST /api/project-status/{projectName}/rfis/sync-all ──
    /**
     * Syncs all RFIs for a project in one operation.
     * Useful for bulk checking for new replies across multiple RFIs.
     */
    @PostMapping("/sync-all")
    public ResponseEntity<ApiResponse<List<RfiSyncResultDto>>> syncAllRfisForProject(
            @PathVariable String projectName) {
        try {
            // Only the RFIs the caller is a participant of are synced (the rest are skipped), and
            // CLOSED / CANCELLED RFIs are left out - see RfiGmailSyncService#syncAllForProject.
            List<RfiSyncResultDto> results = rfiGmailSyncService.syncAllForProject(projectName, currentUsername());
            results.forEach(r -> withAccess(r.getUpdatedRfi()));
            int successCount = (int) results.stream().filter(r -> r.getSuccess()).count();
            int failureCount = results.size() - successCount;
            String message = String.format("Sync complete. %d successful, %d failed", successCount, failureCount);
            return ResponseEntity.ok(ApiResponse.success(message, results));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw RfiErrors.internal("Failed to sync project RFIs", e);
        }
    }
}