package com.example.backend.entity;

import java.time.LocalDateTime;

import com.example.backend.config.UtcLocalDateTimeSerializer;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Data
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "rfis",
    // Two RFIs of one project can never share a number (see RfiServiceImpl#nextRfiNumber).
    // If the database already has duplicates this constraint cannot be created - run
    // sql/01_check_duplicates.sql first.
    // uq_rfi_project_digits: "iRFI#005" and "RFI#005" are the SAME number, so they can never exist together
    // in one project (the full-text key above cannot see that). Cancelled numbers ("iRFI#005-C") have
    // NULL digits on purpose - a cancelled number may be given out again, and NULLs never clash.
    uniqueConstraints = {
        @UniqueConstraint(name = "uq_rfi_project_number", columnNames = {"project_name", "rfi_number"}),
        @UniqueConstraint(name = "uq_rfi_project_digits", columnNames = {"project_name", "rfi_number_digits"})
    },
    indexes = {
    // idx_rfi_project was removed: the composite indexes below already start with project_name.
    // Column NAMES (snake_case) are required here, not Java field names.
    @Index(name = "idx_rfi_project_filters", columnList = "project_name, team_type, discipline"),
    @Index(name = "idx_rfi_gmail_thread_id", columnList = "gmail_thread_id"),
    @Index(name = "idx_rfi_project_priority", columnList = "project_name, priority"),
    // The 60-second reply poll filters on sent_by + status.
    @Index(name = "idx_rfi_sent_by_status", columnList = "sent_by, status")
})
public class Rfi {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_name", nullable = false)
    private String projectName;

    // e.g. "RFI#001" (external) or "iRFI#001" (internal) — unique + sequential per project, one shared counter,
    // see RfiServiceImpl#nextRfiNumber. When an iRFI is sent to the client only the prefix changes.
    @Column(name = "rfi_number", nullable = false)
    private String rfiNumber;

    /**
     * Only the digits of rfiNumber ("005"), filled automatically on save. NULL for a cancelled number.
     * It exists for ONE reason: the unique key uq_rfi_project_digits that stops iRFI#005 and RFI#005
     * from living side by side. Never shown to users.
     */
    @JsonIgnore
    @Column(name = "rfi_number_digits", length = 16)
    private String rfiNumberDigits;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private RfiDiscipline discipline;

    @Enumerated(EnumType.STRING)
    @Column(name = "team_type", nullable = false)
    private RfiTeamType teamType;

    @Column(nullable = false)
    private String subject;

    // How urgently this RFI needs an answer. Defaults to MEDIUM.
    // columnDefinition carries a DB-level DEFAULT on purpose: this project runs
    // with ddl-auto=update, and adding a NOT NULL column to a table that already
    // has rows only works if the database can back-fill them. Every RFI created
    // before this field existed becomes MEDIUM automatically.
    @Enumerated(EnumType.STRING)
    @Column(name = "priority", nullable = false, length = 16,
            columnDefinition = "VARCHAR(16) NOT NULL DEFAULT 'MEDIUM'")
    private RfiPriority priority = RfiPriority.DEFAULT;

    // PROJECTNAME_RFI#NO_SUBJECTNAME_DD-MM-YYYY — generated once at send time, never edited after
    @Column(name = "generated_email_subject", nullable = false)
    private String generatedEmailSubject;

    @Column(name = "email_body", columnDefinition = "TEXT", nullable = false)
    private String emailBody;

    // Snapshot of ProjectStatus.rfiRecipientEmail at send time, so a later
    // change to the project's recipient doesn't rewrite history.
    @Column(name = "recipient_email", nullable = false)
    private String recipientEmail;

    // Comma-separated list of CC recipients captured at send time (mirrors
    // recipientEmail's "snapshot" behavior — editing favorites later never
    // rewrites what an already-sent RFI shows it was CC'd to). Nullable:
    // most RFIs have no CC at all.
    @Column(name = "cc_emails")
    private String ccEmails;

    // EAGER: open-in-view is disabled on this project, so LAZY here would
    // throw "could not initialize proxy - no Session" on serialization —
    // same reasoning already documented on Message.attachments.
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "attachment_id", nullable = false)
    private Attachment attachment;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private RfiStatus status;

    @Column(name = "sent_by")
    private String sentBy;

    @Column(name = "created_at", nullable = false)
    @JsonSerialize(using = UtcLocalDateTimeSerializer.class)
    private LocalDateTime createdAt;

    @Column(name = "sender_email", nullable = false)
    private String senderEmail;

    // Display label for the sender picked in the dropdown (e.g. formatted
    // username) — cosmetic only, shown in the RFI list. senderEmail is the
    // field actually used as Reply-To.
    @Column(name = "sender_name")
    private String senderName;

    // ── Gmail thread and response tracking ───────────────────────────────
    /**
     * Gmail thread ID for this RFI conversation.
     * Set when the RFI is first sent (from the send result).
     * Used to fetch all subsequent replies in the same thread.
     */
    @Column(name = "gmail_thread_id", nullable = true)
    private String gmailThreadId;

    /**
     * Timestamp when the most recent reply was received.
     * Updated by RfiGmailSyncService when new incoming emails are detected.
     */
    @Column(name = "response_received_at")
    @JsonSerialize(using = UtcLocalDateTimeSerializer.class)
    private LocalDateTime responseReceivedAt;

    /**
     * Optional notes/summary of the response(s) received.
     * Can be populated manually by the user when reviewing a response.
     */
    @Column(name = "response_notes", columnDefinition = "TEXT")
    private String responseNotes;

    // ── Internal workflow (Drafter -> Checker -> Owner -> Client) ─────────
    // All nullable: plain external RFIs and RFIs created before this workflow have none of it.
    // The Drafter is the existing sentBy; people are stored as usernames, like sentBy.

    /** The colleague an INTERNAL RFI is sent to for review (resolved from the To address). */
    @Column(name = "checker_username")
    private String checkerUsername;

    /** The Owner (project lead) who turns the approved RFI into an external one and dispatches it. */
    @Column(name = "owner_username")
    private String ownerUsername;

    @Enumerated(EnumType.STRING)
    @Column(name = "internal_stage", length = 32)
    private RfiInternalStage internalStage;

    /** On the generated external draft: id of the approved internal RFI it came from. */
    @Column(name = "source_rfi_id")
    private Long sourceRfiId;

    /** On the approved internal RFI: id of the external draft / RFI generated from it. */
    @Column(name = "forwarded_rfi_id")
    private Long forwardedRfiId;

    // ── Fast-track: Drafter -> Owner, skipping the Checker ──────────────────
    // Set only when someone converted the iRFI into a draft and sent it straight to the Owner
    // instead of waiting for the Checker's approval. Null on the normal Checker-approved path.

    /**
     * Chosen on the New RFI page (internal RFIs only). TRUE = "Person B drafts": the person the RFI is
     * sent to converts it to a draft and sends it straight to the Owner (no approve step). FALSE / null =
     * the normal Checker review (approve or send back).
     */
    @Column(name = "draft_route")
    private Boolean draftRoute;

    /** Username of the person who converted the iRFI to a draft and sent it directly to the Owner. */
    @Column(name = "direct_to_owner_by")
    private String directToOwnerBy;

    /** When that happened. */
    @Column(name = "direct_to_owner_at")
    @JsonSerialize(using = UtcLocalDateTimeSerializer.class)
    private LocalDateTime directToOwnerAt;

    /** The Checker who changed the email subject / body / attachment while approving. Null = nothing was changed. */
    @Column(name = "checker_update_by")
    private String checkerUpdateBy;

    /** What the Checker changed, in words, e.g. "subject, email body, attachment". Shown to the Owner. */
    @Column(name = "checker_update_items")
    private String checkerUpdateItems;

    // ── Internal -> External transition (the SAME record converts in place) ──
    // All nullable: only an RFI that started as an internal "iRFI" and was sent to the client by
    // its Owner has them. The internal history (emails, status rows, files) is never touched.

    /** When the Owner approved + sent it to the client (iRFI became an RFI). The line between internal and client history. */
    @Column(name = "transitioned_at")
    @JsonSerialize(using = UtcLocalDateTimeSerializer.class)
    private LocalDateTime transitionedAt;

    /** Username of the Owner who approved and sent it. */
    @Column(name = "transitioned_by")
    private String transitionedBy;

    /** The Drafter, kept here because sentBy becomes the Owner (whose Gmail sent it to the client). */
    @Column(name = "drafted_by")
    private String draftedBy;

    /** The number it had while internal, e.g. "iRFI#005". The external number keeps the same digits: "RFI#005". */
    @Column(name = "internal_rfi_number")
    private String internalRfiNumber;

    // ── Mail mode (internal RFIs only) ───────────────────────────────────────
    /**
     * Chosen on the New RFI page. TRUE = "Without mail": the RFI and every reply live ONLY inside the
     * app - no Gmail account is used, no email is sent, no Gmail thread exists, nothing is synced.
     * FALSE (the default, and every RFI created before this field existed) = "With mail": the RFI and
     * all replies travel by email inside ONE Gmail thread.
     * It becomes FALSE again when the Owner sends the RFI to the client (it is then a normal mail RFI).
     * columnDefinition carries the DB-level DEFAULT so ddl-auto=update can add the column to a table
     * that already has rows (same trick as priority).
     */
    @Column(name = "in_app_only", nullable = false, columnDefinition = "BOOLEAN NOT NULL DEFAULT FALSE")
    private boolean inAppOnly = false;

    // ── Old (imported) RFI ────────────────────────────────────────────────────
    /**
     * TRUE = this RFI was created BEFORE the project used this app and was added with "Add old RFI": only its
     * latest status, its latest attachment and its subject were entered (NOT its history). It is an INTERNAL RFI
     * (iRFI#nnn) with no review workflow, it is shown everywhere with an "Old RFI" tag, and the app never emails for
     * it. It has NO status buttons: its status moves only when emails are added to it from the Inbox.
     * FALSE (default, and every RFI created before this field existed) = a normal RFI.
     * columnDefinition carries the DB-level DEFAULT so ddl-auto=update can add the column to a table that
     * already has rows (same trick as inAppOnly / priority).
     */
    @Column(name = "legacy_rfi", nullable = false, columnDefinition = "BOOLEAN NOT NULL DEFAULT FALSE")
    private boolean legacyRfi = false;

    // ── Per-viewer access info (NOT stored in the database) ──────────────
    // Filled in by RfiAccessService for whoever is looking at the RFI right
    // now, so the app knows whether to show the action buttons.
    // @Transient = JPA ignores it, no database column is created.
    @Transient
    private RfiParticipantRole participantRole;

    @Transient
    private boolean canModify;

    // True when the person looking at this RFI RECEIVED it (their email is on the
    // To/CC list and they are not the one who sent it). The app uses it to show
    // "Received" instead of "Sent" - e.g. an employee who gets an INTERNAL RFI.
    // Not stored in the database.
    @Transient
    private boolean receivedByViewer;

    // The viewer's part in the internal workflow on THIS RFI: DRAFTER, CHECKER, OWNER or null.
    // The app uses it to decide which workflow buttons to show. Not stored in the database.
    @Transient
    private String internalRole;

    // ── "My RFIs" dashboard section (NOT stored in the database) ─────────
    // Filled in ONLY by RfiMyListService (GET /api/rfis/mine). Everywhere else they stay null,
    // and null fields are left out of the JSON (spring.jackson.default-property-inclusion=non_null).

    /**
     * Latest activity on this RFI = the newest of: created, last reply received, last status
     * change, last email sent or received. Drives the "recently updated" order of the list.
     */
    @Transient
    @JsonSerialize(using = UtcLocalDateTimeSerializer.class)
    private LocalDateTime lastUpdatedAt;

     /**
     * Same moment as lastUpdatedAt, written as an explicit UTC instant (e.g. "2026-11-12T07:23:00Z").
     * lastUpdatedAt has no zone, so a browser can only guess its zone; this one cannot be misread.
     */
    @Transient
    private String lastUpdatedAtUtc;

    /**
     * "TO" or "CC": which list the logged-in person is on for THIS RFI. Kept separate from
     * participantRole on purpose - a "View only" person has participantRole VIEWER on every RFI,
     * but is still on the To/CC list and the dashboard must say which one.
     */
    @Transient
    private String viewerListRole;

    // Safety net: a null here (e.g. built via the all-args constructor) must never
    // reach the NOT NULL column.
    @PrePersist
    void applyDefaults() {
        if (priority == null) {
            priority = RfiPriority.DEFAULT;
        }
        refreshNumberDigits();
    }

    @PreUpdate
    void onUpdate() {
        refreshNumberDigits();
    }

    private static final java.util.regex.Pattern NUMBER_DIGITS = java.util.regex.Pattern.compile("#(\\d{1,9})");

    /** Keeps rfiNumberDigits in step with rfiNumber (null when the number is cancelled or has no digits). */
    private void refreshNumberDigits() {
        if (rfiNumber == null || rfiNumber.matches(".*-C\\d*$")) {
            rfiNumberDigits = null;
            return;
        }
        java.util.regex.Matcher m = NUMBER_DIGITS.matcher(rfiNumber);
        rfiNumberDigits = m.find() ? m.group(1) : null;
    }
}