// package com.example.backend.repository;

// import java.util.List;

// @Repository
// public interface RfiRepository extends JpaRepository<Rfi, Long> {

//     List<Rfi> findByProjectNameOrderByIdAsc(String projectName);

package com.example.backend.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.LockModeType;

import com.example.backend.entity.Rfi;
import com.example.backend.entity.RfiDiscipline;
import com.example.backend.entity.RfiInternalStage;
import com.example.backend.entity.RfiPriority;
import com.example.backend.entity.RfiStatus;
import com.example.backend.entity.RfiTeamType;

@Repository
public interface RfiRepository extends JpaRepository<Rfi, Long> {

    /**
     * Loads one RFI and LOCKS its row until the surrounding transaction ends (SELECT ... FOR UPDATE).
     * Used by every change that rewrites an RFI's status, so a manual change, a reply and the Gmail
     * sync can no longer silently overwrite one another. Must be called inside a transaction, as
     * the FIRST read of that RFI in it.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Rfi r WHERE r.id = :id")
    Optional<Rfi> findByIdForUpdate(@Param("id") Long id);

    // Rfi.attachment is EAGER. Without the entity graph Hibernate loads the RFIs in one query
    // and then runs ONE extra "select ... from attachments where id=?" PER RFI (N+1).
    // The entity graph pulls the attachment in with a single JOIN instead.
    @EntityGraph(attributePaths = "attachment")
    List<Rfi> findByProjectNameOrderByIdAsc(String projectName);

    /** "Search RFIs" body switch: RFIs of one project whose first (composed) email body contains the text. Ids only. */
    @Query("SELECT r.id FROM Rfi r WHERE r.projectName = :project AND lower(r.emailBody) LIKE :pattern ESCAPE '!'")
    List<Long> findIdsByEmailBodyInProject(@Param("project") String project, @Param("pattern") String pattern);

    /** Cross-project body search: RFIs of ANY project whose first (composed) email body contains the text. Ids only. */
    @Query("SELECT r.id FROM Rfi r WHERE lower(r.emailBody) LIKE :pattern ESCAPE '!'")
    List<Long> findIdsByEmailBodyAllProjects(@Param("pattern") String pattern);

    /** Small rows (id, projectName, rfiNumber, subject, status) for the cross-project body search; no bodies are read. */
    @Query("SELECT r.id, r.projectName, r.rfiNumber, r.subject, r.status FROM Rfi r WHERE r.id IN :ids ORDER BY r.id DESC")
    List<Object[]> findSearchHitRows(@Param("ids") java.util.Collection<Long> ids);

    /** Null teamType/discipline/priority means "don't filter on that field" — backs the ALL option in every filter. */
    @EntityGraph(attributePaths = "attachment")
    @Query("SELECT r FROM Rfi r WHERE r.projectName = :projectName " +
           "AND (:teamType IS NULL OR r.teamType = :teamType) " +
           "AND (:discipline IS NULL OR r.discipline = :discipline) " +
           "AND (:priority IS NULL OR r.priority = :priority) " +
           "ORDER BY r.id DESC")
    List<Rfi> findByProjectNameWithFilters(
        @Param("projectName") String projectName,
        @Param("teamType") RfiTeamType teamType,
        @Param("discipline") RfiDiscipline discipline,
        @Param("priority") RfiPriority priority
    );

    /** Same filters, but across ALL projects — backs the "All projects" RFI dashboard. */
    @EntityGraph(attributePaths = "attachment")
    @Query("SELECT r FROM Rfi r WHERE (:teamType IS NULL OR r.teamType = :teamType) " +
           "AND (:discipline IS NULL OR r.discipline = :discipline) " +
           "AND (:priority IS NULL OR r.priority = :priority) " +
           "ORDER BY r.id DESC")
    List<Rfi> findAllWithFilters(
        @Param("teamType") RfiTeamType teamType,
        @Param("discipline") RfiDiscipline discipline,
        @Param("priority") RfiPriority priority
    );

    /**
     * Sync-all: only RFIs whose status is NOT in {@code excluded} (e.g. CLOSED / CANCELLED), oldest first.
     * "Without mail" (in-app only) RFIs have no Gmail thread, so they are never part of a Gmail sync.
     */
    @EntityGraph(attributePaths = "attachment")
    @Query("SELECT r FROM Rfi r WHERE r.projectName = :projectName AND r.status NOT IN :excluded AND r.inAppOnly = false ORDER BY r.id ASC")
    List<Rfi> findActiveByProjectName(@Param("projectName") String projectName,
                                      @Param("excluded") Collection<RfiStatus> excluded);

    /**
     * One-time clean-up: removes leading/trailing blanks from sent_by (so the queries below can use
     * the index). Returns the number of rows changed; 0 on every later start.
     */
    @Transactional
    @Modifying
    @Query(value = "UPDATE rfis SET sent_by = TRIM(sent_by) "
            + "WHERE sent_by IS NOT NULL AND CHAR_LENGTH(sent_by) <> CHAR_LENGTH(TRIM(sent_by))",
            nativeQuery = true)
    int trimSentBy();

    /**
     * Counts the number of RFIs for a given project.
     * Used to generate the next sequential RFI number.
     */
    long countByProjectName(String projectName);

    /** Every email subject already used by an RFI of this project (to keep subjects unique). */
    @Query("SELECT r.generatedEmailSubject FROM Rfi r WHERE r.projectName = :projectName")
    List<String> findGeneratedSubjectsByProjectName(@Param("projectName") String projectName);

    /** All RFI numbers (e.g. "RFI#001") already issued for a project — used to find the highest one. */
    @Query("SELECT r.rfiNumber FROM Rfi r WHERE r.projectName = :projectName")
    List<String> findRfiNumbersByProjectName(@Param("projectName") String projectName);

    /**
     * Numbers of the OLD RFIs (added with "Add old RFI") of a project. They keep the number they already had, so
     * the numbering must never try to "fill the holes" between them (see RfiServiceImpl#nextRfiNumber).
     */
    @Query("SELECT r.rfiNumber FROM Rfi r WHERE r.projectName = :projectName AND r.legacyRfi = true")
    List<String> findLegacyRfiNumbersByProjectName(@Param("projectName") String projectName);

    // ------------------------------------------------------------------
    // Auto reply check — tiny projections only (no attachment join, no
    // full entity) so the periodic "any new replies?" pass stays cheap.
    // ------------------------------------------------------------------

    /** For "Add from Inbox": of the given Gmail thread ids, the ones that are the main thread of some RFI. */
    @Query("SELECT DISTINCT r.gmailThreadId FROM Rfi r WHERE r.gmailThreadId IN :threadIds")
    List<String> findRfiThreadIds(@Param("threadIds") Collection<String> threadIds);

    interface WatchedRfiRow {
        Long getId();
        String getGmailThreadId();
    }

    /** One sender's RFIs that could still receive a reply (thread known, status not excluded). */
    @Query("SELECT r.id AS id, r.gmailThreadId AS gmailThreadId FROM Rfi r " +
           "WHERE r.sentBy = :sentBy AND r.gmailThreadId IS NOT NULL AND r.status NOT IN :excluded")
    List<WatchedRfiRow> findWatchedBySender(@Param("sentBy") String sentBy,
                                            @Param("excluded") Collection<RfiStatus> excluded);

    /** Every sender that currently has at least one watched RFI (used by the optional background check). */
    @Query("SELECT DISTINCT r.sentBy FROM Rfi r " +
           "WHERE r.sentBy IS NOT NULL AND r.gmailThreadId IS NOT NULL AND r.status NOT IN :excluded")
    List<String> findSendersWithWatchedRfis(@Param("excluded") Collection<RfiStatus> excluded);

    /** Just the project name of one RFI (used to check "does this RFI belong to the project in the URL?"). */
    @Query("SELECT r.projectName FROM Rfi r WHERE r.id = :id")
    Optional<String> findProjectNameById(@Param("id") Long id);

    /**
     * One row per (project, status, priority, team type) with how many RFIs share it and the oldest
     * creation time. Backs the dashboard "Projects" cards: the database does the counting, so the
     * server receives a handful of rows instead of one row per RFI.
     */
    interface SummaryGroupRow {
        String getProjectName();
        RfiStatus getStatus();
        RfiPriority getPriority();
        RfiTeamType getTeamType();
        Long getCnt();
        LocalDateTime getOldestAt();
    }

    @Query("SELECT r.projectName AS projectName, r.status AS status, r.priority AS priority, r.teamType AS teamType, " +
           "COUNT(r) AS cnt, MIN(r.createdAt) AS oldestAt " +
           "FROM Rfi r WHERE r.projectName IS NOT NULL " +
           "GROUP BY r.projectName, r.status, r.priority, r.teamType")
    List<SummaryGroupRow> findSummaryGroups();

    /** Four small columns of one RFI: all the RFI Dashboard "Projects" cards need to count it. */
    interface SummaryRow {
        String getProjectName();
        RfiStatus getStatus();
        RfiPriority getPriority();
        LocalDateTime getCreatedAt();
        /** INTERNAL (employees only) or EXTERNAL (client). Internal RFIs must not count as "waiting on the client". */
        RfiTeamType getTeamType();
    }

    /**
     * Light read for the per-project RFI numbers. Loads NO email bodies and NO attachments
     * (unlike findAllWithFilters), so it stays fast however many RFIs there are.
     */
    @Query("SELECT r.projectName AS projectName, r.status AS status, r.priority AS priority, r.createdAt AS createdAt, r.teamType AS teamType " +
           "FROM Rfi r WHERE r.projectName IS NOT NULL")
    List<SummaryRow> findSummaryRows();

    /**
     * "My RFIs" (dashboard): every RFI whose To, CC or From (sender) text contains the given
     * LOWER-CASED address text, across ALL projects. {@code pattern} is "%address%".
     * This is only a cheap pre-filter: a LIKE also matches "an@x.com" inside "joan@x.com", so the
     * caller must confirm with an exact address match (RfiAccessService#roleOfEmail / normalizeEmail).
     */
    @EntityGraph(attributePaths = "attachment")
    @Query("SELECT r FROM Rfi r WHERE LOWER(r.recipientEmail) LIKE :pattern OR LOWER(r.ccEmails) LIKE :pattern " +
           "OR LOWER(r.senderEmail) LIKE :pattern")
    List<Rfi> findMentioningEmail(@Param("pattern") String pattern);

    /** Just the three address columns of the RFIs that mention an address (cheap: no attachments loaded). */
    interface AddressRow {
        String getRecipientEmail();
        String getCcEmails();
        String getSenderEmail();
    }

    @Query("SELECT r.recipientEmail AS recipientEmail, r.ccEmails AS ccEmails, r.senderEmail AS senderEmail " +
           "FROM Rfi r WHERE LOWER(r.recipientEmail) LIKE :pattern OR LOWER(r.ccEmails) LIKE :pattern " +
           "OR LOWER(r.senderEmail) LIKE :pattern")
    List<AddressRow> findAddressRowsMentioning(@Param("pattern") String pattern);

    /**
     * "My RFIs" (dashboard), Owners: the ACTIVE drafts waiting for the Owner - stage DRAFT_OWNER and a
     * status in {@code statuses} (DRAFTING / INTERNAL_APPROVED), so drafts that were already sent,
     * closed or cancelled are left out. {@code allOwners} = true for an OWNER-role account (it
     * may send any draft); otherwise only the drafts assigned to {@code owner} (lower-cased username).
     */
    @EntityGraph(attributePaths = "attachment")
    @Query("SELECT r FROM Rfi r WHERE r.internalStage = :stage AND r.status IN :statuses " +
           "AND (:allOwners = TRUE OR LOWER(TRIM(r.ownerUsername)) = :owner)")
    List<Rfi> findAwaitingOwner(@Param("stage") RfiInternalStage stage,
                                @Param("allOwners") boolean allOwners,
                                @Param("owner") String owner,
                                @Param("statuses") Collection<RfiStatus> statuses);

    // ------------------------------------------------------------------
    // Inbox tab: "is this mail already associated with an RFI?" (by subject / RFI number) and
    // "which addresses belong to our own company?". Tiny projections, one query per page.
    // ------------------------------------------------------------------

    /** Of the given (reply-prefix-free) subjects, the ones that are the generated email subject of some RFI. */
    @Query("SELECT DISTINCT r.generatedEmailSubject FROM Rfi r WHERE r.generatedEmailSubject IN :subjects")
    List<String> findExistingEmailSubjects(@Param("subjects") Collection<String> subjects);

    interface NumberProjectRow {
        String getProjectName();
    }

    /** Project names of the RFIs whose number has these digits (e.g. "051" for iRFI#051 / RFI#051). */
    @Query("SELECT r.projectName AS projectName FROM Rfi r WHERE r.rfiNumberDigits IN :digits")
    List<NumberProjectRow> findProjectsByNumberDigits(@Param("digits") Collection<String> digits);

    /** Every address an RFI was ever sent from: those are people of our own company. */
    @Query("SELECT DISTINCT r.senderEmail FROM Rfi r WHERE r.senderEmail IS NOT NULL")
    List<String> findDistinctSenderEmails();
}