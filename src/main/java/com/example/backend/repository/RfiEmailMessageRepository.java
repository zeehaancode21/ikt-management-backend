package com.example.backend.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.example.backend.entity.RfiEmailMessage;

/**
 * Repository for RfiEmailMessage entities.
 * Handles fetching email messages, checking for duplicates, and building communication history.
 */
@Repository
public interface RfiEmailMessageRepository extends JpaRepository<RfiEmailMessage, Long> {

    /**
     * Fetches all email messages for an RFI, ordered by date (oldest first).
     */
    List<RfiEmailMessage> findByRfiIdOrderByMessageDateAsc(Long rfiId);

    /** The stored emails of ONE RFI with these Gmail message ids (the mails just added from the Inbox). */
    List<RfiEmailMessage> findByRfiIdAndGmailMessageIdIn(Long rfiId, java.util.Collection<String> gmailMessageIds);

    /**
     * Of the given Gmail message ids, the ones that are already stored. ONE query for a whole
     * thread instead of one existsBy... query per message.
     */
    @Query("select m.gmailMessageId from RfiEmailMessage m where m.gmailMessageId in :ids")
    List<String> findExistingGmailMessageIds(@Param("ids") Collection<String> ids);

    /**
     * For "Link from Inbox": of the given Gmail message ids, the ones already stored, together with
     * the RFI they belong to. Each row is [gmailMessageId, rfiId, rfiNumber]. ONE query for a whole
     * page of the inbox list (the join only touches the few rows that match).
     */
    @Query("select m.gmailMessageId, m.rfi.id, m.rfi.rfiNumber from RfiEmailMessage m "
         + "where m.gmailMessageId in :ids")
    List<Object[]> findLinkedRfis(@Param("ids") Collection<String> ids);

    /**
     * For "Add from Inbox": of the given Gmail thread ids, the ones that already hold at least one
     * stored RFI email (under ANY RFI). Those conversations belong to an RFI already.
     */
    @Query("select distinct m.gmailThreadId from RfiEmailMessage m where m.gmailThreadId in :threadIds")
    List<String> findStoredThreadIds(@Param("threadIds") Collection<String> threadIds);

    /**
     * True when this RFI already has an email with that RFC Message-ID header.
     * Stops the owner's Gmail sync from importing a second copy of a reply the
     * app already stored when a CC person sent it from their own Gmail.
     */
    boolean existsByRfiIdAndRfcMessageId(Long rfiId, String rfcMessageId);

    /**
     * Finds the most recent message (either direction) for an RFI.
     * Used to anchor In-Reply-To/References headers when resubmitting.
     */
    Optional<RfiEmailMessage> findFirstByRfiIdOrderByMessageDateDesc(Long rfiId);

    /** One row per RFI: the date of its newest email (sent or received). */
    interface LastMessageRow {
        Long getRfiId();
        LocalDateTime getLastAt();
    }

    /**
     * Newest email (either direction) of each of the given RFIs - ONE grouped query for a whole list
     * (backs the "recently updated" order of the dashboard's "My RFIs" section). Uses the
     * idx_rfi_email_rfi_date index.
     */
    @Query("select m.rfi.id as rfiId, max(m.messageDate) as lastAt from RfiEmailMessage m "
         + "where m.rfi.id in :rfiIds group by m.rfi.id")
    List<LastMessageRow> findLastMessageDateByRfiIds(@Param("rfiIds") Collection<Long> rfiIds);

    /**
     * Ids (ascending, after {@code afterId}) of imported/sent Gmail messages that still have at
     * least one attachment which is NOT yet read from Gmail. Used by GmailAttachmentOffloadService.
     */
    @Query("select m.id from RfiEmailMessage m "
         + "where m.gmailMessageId is not null and m.id > :afterId "
         + "and exists (select x.id from m.attachments x where x.gmailMessageId is null) "
         + "order by m.id")
    List<Long> findIdsWithStoredAttachmentsAfter(@Param("afterId") Long afterId, Pageable pageable);

    /**
     * "Search RFIs" with the body switch on: ids of the RFIs of ONE project that have an email (sent or received)
     * whose subject, body or preview contains the text. {@code pattern} is already lower-case, wrapped in % and
     * escaped with '!'. Returns ids only (a few bytes each) - nothing is stored or copied anywhere.
     */
    @Query("select distinct m.rfi.id from RfiEmailMessage m where m.rfi.projectName = :project and ("
         + "lower(m.bodyText) like :pattern escape '!' or lower(m.subject) like :pattern escape '!' "
         + "or lower(m.snippet) like :pattern escape '!')")
    List<Long> findRfiIdsByTextInProject(@Param("project") String project, @Param("pattern") String pattern);

    /** Same search as above but across EVERY project (cross-project body search). Ids only. */
    @Query("select distinct m.rfi.id from RfiEmailMessage m where ("
         + "lower(m.bodyText) like :pattern escape '!' or lower(m.subject) like :pattern escape '!' "
         + "or lower(m.snippet) like :pattern escape '!')")
    List<Long> findRfiIdsByTextAllProjects(@Param("pattern") String pattern);

    /** Username that sent the RFI this message belongs to (= owner of the mailbox the message sits in). */
    @Query("select m.rfi.sentBy from RfiEmailMessage m where m.id = :id")
    Optional<String> findSentByOfMessage(@Param("id") Long id);
}