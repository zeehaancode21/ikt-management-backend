package com.example.backend.repository;

import java.util.List;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import com.example.backend.entity.UserEmailAlias;

/**
 * Read-only lists of email addresses that belong to OUR OWN company's people. Used by the RFI Inbox tab
 * ("Same company" shows them, "Anyone (search)" hides them).
 *
 * Every query returns ONE column of plain text (no entities, no joins), so it is cheap on the database.
 * The result is never cached or stored.
 */
public interface RfiCompanyEmailRepository extends Repository<UserEmailAlias, Long> {

    /** Email on each employee profile. */
    @Query("select e.email from EmployeeProfile e where e.email is not null")
    List<String> findProfileEmails();

    /** Old addresses of employees who changed their email (mail may still arrive from them). */
    @Query("select a.email from UserEmailAlias a")
    List<String> findAliasEmails();

    /** The Gmail address each employee connected in RFI Settings. */
    @Query("select s.gmailEmail from RfiSettings s where s.gmailEmail is not null")
    List<String> findGmailSettingsEmails();

    /** The "from" address each employee set in RFI Settings. */
    @Query("select s.fromEmailAddress from RfiSettings s where s.fromEmailAddress is not null and s.fromEmailAddress <> ''")
    List<String> findFromSettingsEmails();

    /** To lists of internal RFIs (those are sent to employees). May hold several addresses in one text. */
    @Query("select distinct r.recipientEmail from Rfi r where r.teamType = com.example.backend.entity.RfiTeamType.INTERNAL and r.recipientEmail is not null")
    List<String> findInternalToLists();

    /** CC lists of internal RFIs. May hold several addresses in one text. */
    @Query("select distinct r.ccEmails from Rfi r where r.teamType = com.example.backend.entity.RfiTeamType.INTERNAL and r.ccEmails is not null")
    List<String> findInternalCcLists();
}