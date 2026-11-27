package com.example.backend.service;

import java.util.List;

import org.springframework.web.multipart.MultipartFile;

import com.example.backend.dto.RfiEmailPreviewDto;
import com.example.backend.dto.RfiTimelineEventDto;
import com.example.backend.entity.Rfi;
import com.example.backend.entity.RfiDiscipline;
import com.example.backend.entity.RfiPriority;
import com.example.backend.entity.RfiStatus;
import com.example.backend.entity.RfiTeamType;

public interface RfiService {

    /** Null teamType / discipline / priority means "don't filter on that field". */
    List<Rfi> getRfisByProject(String projectName, RfiTeamType teamType, RfiDiscipline discipline, RfiPriority priority);

    /** RFIs of every project, newest first. Null filters mean "don't filter on that field". */
    List<Rfi> getAllRfis(RfiTeamType teamType, RfiDiscipline discipline, RfiPriority priority);

    Rfi getRfiById(Long id);

    /**
     * Read-only preview of the generated email subject + default email body
     * for a would-be RFI on this project, WITHOUT persisting anything or
     * consuming an RFI number. Powers the editable email-body preview on the
     * "New RFI" form.
     */
    RfiEmailPreviewDto previewEmail(String projectName, String subject, Integer startingNumber);

    /** Same, but numbered for the team type: INTERNAL previews "iRFI#005", EXTERNAL "RFI#005". */
    RfiEmailPreviewDto previewEmail(String projectName, String subject, Integer startingNumber,
                                    com.example.backend.entity.RfiTeamType teamType);

        /**
     * @param emailBody optional user-edited email body. When null/blank, the
     *                   default template (identical to previewEmail's) is
     *                   used — same behavior as before this field existed.
     *                   When provided, it's sent as-is instead of the
     *                   generated default.
     * @param ccEmails   optional comma-separated list of CC recipient
     *                   addresses. Blank entries are ignored. Each address
     *                   that's actually used is recorded onto the RFI
     *                   Settings "known CC addresses" list once the send
     *                   succeeds — see RfiSettingsService#recordContactUsage.
     * @param ownerUsername INTERNAL RFIs only: the Owner who will dispatch the approved RFI to the
     *                   client. Null = the first user with the OWNER role. Ignored for EXTERNAL RFIs.
     * @param draftRoute INTERNAL RFIs only, and only when the To person is an Owner: true = the RFI reaches that
     *                   Owner directly as a DRAFT (status DRAFTING, stage DRAFT_OWNER, no Checker review).
     *                   False = normal Checker review.
     * @param inAppOnly  INTERNAL RFIs only. true = "Without mail": nothing is emailed, no Gmail account is needed and
     *                   the whole conversation stays inside the app (small database footprint). false = "With mail":
     *                   the RFI and every reply travel by email in ONE Gmail thread.
     * @param priority   optional. Null falls back to {@link RfiPriority#DEFAULT} (MEDIUM).
     * @param startingNumber optional. Only honoured when the project has NO RFIs yet:
     *                   the first RFI is numbered with this value instead of 1
     *                   (later RFIs continue from it). Ignored otherwise.
     */
    Rfi createAndSendRfi(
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
    ) throws Exception;

    /**
     * Adds an OLD RFI (one created before the project used this app): its number, its LATEST status, its latest
     * PDF and its subject - not its history. It is an INTERNAL RFI ("iRFI#007") flagged {@code legacyRfi}.
     * The app never emails for it and offers no status buttons: its status moves only when emails are added to it
     * from the Inbox.
     *
     * @param oldNumber    the number the old RFI already has (7 -> "iRFI#007"). Must not exist in the project yet.
     * @param latestStatus the status the old RFI is in today (Open, Response received, Partially answered,
     *                     Under review, Outstanding, Resubmitted, Reopened or Closed).
     * @param statusNote   optional free text kept on the first timeline line.
     */
    Rfi importOldRfi(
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
    ) throws Exception;

    /**
     * User-controlled status change (Close / Reopen / Outstanding / Under
     * Review / etc). Always recorded in RfiStatusHistory with changedBy and
     * a timestamp. Never invoked automatically by the Gmail sync job — see
     * RfiGmailSyncService, which is the only other place status is changed.
     */
    Rfi updateStatus(Long rfiId, RfiStatus newStatus, String note, String changedBy);

    /**
     * Same, with {@code viaInbox}: true ONLY when the status was chosen in the "add emails from the Inbox" dialog.
     * An OLD RFI refuses every other manual status change; it accepts this one.
     */
    Rfi updateStatus(Long rfiId, RfiStatus newStatus, String note, String changedBy, boolean viaInbox);

    /**
     * Same as the {@code viaInbox} call, plus {@code emailIds}: the Gmail ids of the emails that were JUST added together
     * with this status. The status change is stamped with the date of those emails (newest of them), so on the
     * timeline "email 1 + status 1" stay together, then "email 2 + status 2". Null / empty = the newest email of the RFI.
     */
    Rfi updateStatus(Long rfiId, RfiStatus newStatus, String note, String changedBy, boolean viaInbox,
                     java.util.List<String> emailIds);

    /**
     * Changes an RFI's priority. Priority is metadata only: it never touches the
     * status, the Gmail thread, or anything already sent. No-op when unchanged.
     */
    Rfi updatePriority(Long rfiId, RfiPriority priority, String changedBy);

    /**
     * The RFI's full communication + status timeline, oldest first:
     * RFI Created -> Email Sent -> Response Received -> ... -> Status Changed.
     */
    List<RfiTimelineEventDto> getRfiHistory(Long rfiId);

    /**
     * Same timeline, but marks (per viewer) the original RFI email as
     * "received" when the viewer is a recipient and not the sender.
     */
    List<RfiTimelineEventDto> getRfiHistory(Long rfiId, String viewerUsername);

    /** Same timeline for an RFI that is already loaded (avoids reading the RFI a second time). */
    List<RfiTimelineEventDto> getRfiHistory(Rfi rfi, String viewerUsername);

    /**
     * Sends a follow-up message (+ optional attachments) into the RFI's
     * EXISTING Gmail thread and moves its status to RESUBMITTED in one
     * atomic operation. Recorded as an EMAIL_SENT message and a
     * STATUS_CHANGED history row, same as createAndSendRfi / updateStatus.
     */
    Rfi resubmitRfi(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception;

    /**
     * Sends a follow-up message (+ optional attachments) into the RFI's
     * EXISTING Gmail thread and moves its status to REOPENED in one atomic
     * operation. Identical contract to resubmitRfi, just a different target
     * status — used from the "Reopen" action once an RFI is CLOSED.
     */
    Rfi reopenRfi(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception;

    /**
     * Sends a reply into the RFI's existing Gmail thread. Only people on the
     * To/CC list may do this. The new global status depends on who replies:
     *   CC replies                -> RESUBMITTED
     *   TO replies                -> RESPONSE_RECEIVED
     *   TO replies + resubmit=true -> RESUBMITTED
     * See RfiStatusPolicy.
     */
    Rfi replyToRfi(Long rfiId, String message, List<MultipartFile> attachments,
                   boolean explicitResubmit, String performedBy) throws Exception;

    /**
     * "Remind client": sends a short follow-up (the pre-written text the screen supplies) into the RFI's EXISTING Gmail
     * thread while it is still waiting for a reply. The status is NOT changed; the reminder only shows on the timeline.
     * Only for INTERNAL RFIs, only by the person who sent the RFI.
     */
    Rfi remindRfi(Long rfiId, String message, String performedBy) throws Exception;

    // ── Internal workflow: Drafter -> Checker -> Owner -> Client ──────────────

    /**
     * Checker sends an INTERNAL RFI back to the Drafter with feedback and OPTIONAL files. On a "with mail" RFI
     * the feedback goes out as an email in the RFI's Gmail thread (saved inside the app when there is no mail).
     * @param status UNDER_REVIEW or OUTSTANDING
     */
    Rfi requestInternalRevision(Long rfiId, RfiStatus status, String note, List<MultipartFile> attachments, String performedBy) throws Exception;

    /**
     * Drafter sends the revised RFI to the Checker again (same Gmail thread). Status goes back to OPEN.
     */
    Rfi resubmitInternalRfi(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception;

    /**
     * Checker approves an INTERNAL RFI. The SAME record (no new RFI is created) becomes a Draft: status
     * DRAFTING, stage DRAFT_OWNER, teamType stays INTERNAL and the number stays iRFI#nnn. Only when the
     * Owner sends it to the client does it become EXTERNAL (status OPEN, iRFI#nnn -> RFI#nnn).
     * The Checker may also UPDATE the email while approving: a new {@code subject}, a new {@code emailBody}
     * and / or a PDF in {@code attachments} (the newest PDF becomes the document the Owner sends by default).
     * All three are optional; what changed is recorded on the RFI so the Owner is told it came from the Checker.
     * The Checker's note and OPTIONAL files are added to the RFI's email thread (or saved in the app when
     * there is no mail).
     */
    Rfi approveInternalRfi(Long rfiId, String note, String subject, String emailBody,
                           List<MultipartFile> attachments, String performedBy) throws Exception;

    /**
     * Owner sends the Draft back to the Checker with required comments and optional files. The SAME record
     * returns to stage CHECKER_REVIEW and status OPEN (saved in the app, no email is sent).
     */
    Rfi sendBackToChecker(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception;

    /**
     * Owner presses "Resubmit" on a draft: the draft goes back to the person who created it (the one who
     * sent it to the Owner) with required comments and optional files. Status UNDER_REVIEW, stage
     * REVISION_REQUESTED. The creator revises it and uses "Resubmit" (resubmitInternalRfi) to return it to the
     * Owner. Saved in the app, no email is sent. Nothing goes to the client.
     */
    Rfi returnDraftToCreator(Long rfiId, String message, List<MultipartFile> attachments, String performedBy) throws Exception;

    /**
     * Owner picks WHICH PDF goes to the client with "Approve &amp; Send". The file must already be on this RFI
     * (the one it was created with, or one added later by the Drafter / Checker / Owner on its thread) and
     * must be a PDF. It becomes the draft's main attachment. Nothing is uploaded or copied.
     */
    Rfi selectDraftAttachment(Long rfiId, Long attachmentId, String performedBy) throws Exception;

    /** Owner edits the generated draft before sending. A null field is left unchanged. */
    Rfi updateDraft(Long draftId, String subject, String emailBody, MultipartFile attachment, String performedBy) throws Exception;

    /**
     * Owner sends it to the client ("Approve & Send"). An internal RFI converts IN PLACE: teamType
     * EXTERNAL, number iRFI#005 -> RFI#005, status OPEN, a "Transitioned to External" marker, and all
     * internal history kept. (An older generated draft is simply sent as before.)
     * toEmails is required; ccEmails is optional.
     */
    Rfi dispatchDraft(Long draftId, String toEmails, String ccEmails, String performedBy) throws Exception;
}