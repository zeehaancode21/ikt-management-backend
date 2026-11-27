package com.example.backend.entity;

import java.time.LocalDateTime;

import org.hibernate.annotations.CreationTimestamp;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OwnerMail.java  (NEW FILE)
 * ---------------------------------------------------------------------
 * One row = one "send" from the Owner's header mail button (which can go to
 * one person, a hand-picked group, all leads or everyone). Only ONE row is
 * stored per send (not one per recipient), so history stays tiny.
 *
 * Deleting a row from the Owner's history clears the data from the database
 * for good. Optionally the copies in the Owner's Gmail "Sent" folder can be
 * moved to Trash too (see gmailMessageIdsJson).
 *
 * Table is created automatically (spring.jpa.hibernate.ddl-auto=update).
 * If you run with JPA_DDL_AUTO=none, create the table by hand from the
 * columns below (owner_mails).
 * ---------------------------------------------------------------------
 */
@Entity
@Data
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "owner_mails", indexes = {
        @Index(name = "idx_owner_mails_sender_created", columnList = "sent_by, created_at")
})
public class OwnerMail {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Username of the owner who sent it. */
    @Column(name = "sent_by", nullable = false, length = 150)
    private String sentBy;

    @Column(nullable = false, length = 300)
    private String subject;

    /** The body exactly as written by the owner (may contain {{name}}). */
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String body;

    /** Short summary of the "To" pick: ALL | LEADS | EDITORS | CHECKERS | MODULARS | SELECTED | MIXED */
    @Column(nullable = false, length = 20)
    private String audience;

    /** JSON array of the "To" email addresses it was sent to. */
    @Column(name = "recipients_json", columnDefinition = "LONGTEXT")
    private String recipientsJson;

    /** JSON array of the "CC" email addresses (null / [] when there was no CC). */
    @Column(name = "cc_json", columnDefinition = "LONGTEXT")
    private String ccJson;

    /** true = one single email (everyone visible in To/CC); false/null = a separate email per person. */
    @Column(name = "one_email")
    private Boolean oneEmail;

    /** JSON array of the addresses Gmail rejected (empty when everything went out). */
    @Column(name = "failed_json", columnDefinition = "LONGTEXT")
    private String failedJson;

    @Column(name = "total_count", nullable = false)
    private int totalCount;

    @Column(name = "sent_count", nullable = false)
    private int sentCount;

    @Column(name = "failed_count", nullable = false)
    private int failedCount;

    /** What the owner typed into the AI box (null when the body was written by hand). */
    @Column(name = "ai_prompt", columnDefinition = "TEXT")
    private String aiPrompt;

    /** Gmail message ids of the sent copies, so they can be trashed in Gmail on request. */
    @Column(name = "gmail_message_ids_json", columnDefinition = "LONGTEXT")
    private String gmailMessageIdsJson;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;
}