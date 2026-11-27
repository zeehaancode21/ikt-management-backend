package com.example.backend.entity;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * An inbox email the person removed from the RFI "Inbox" tab ("I do not need this one").
 *
 * Only the Gmail message id is stored (no subject, no body, no addresses), per user, so the mail is
 * never offered again in ANY of the three lists (People on my RFIs / Same company / Everyone else).
 * The mail itself is NOT touched in Gmail - it stays in the person's mailbox.
 *
 * The table is created automatically on startup (ddl-auto=update).
 */
@Entity
@Table(name = "rfi_inbox_dismissed",
        uniqueConstraints = @UniqueConstraint(name = "uq_rfi_inbox_dismissed_user_msg",
                columnNames = {"user_id", "gmail_message_id"}),
        indexes = @Index(name = "idx_rfi_inbox_dismissed_user", columnList = "user_id"))
public class RfiInboxDismissed {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "gmail_message_id", nullable = false, length = 64)
    private String gmailMessageId;

    @Column(name = "dismissed_at", nullable = false)
    private Instant dismissedAt = Instant.now();

    public RfiInboxDismissed() {
    }

    public RfiInboxDismissed(Long userId, String gmailMessageId) {
        this.userId = userId;
        this.gmailMessageId = gmailMessageId;
        this.dismissedAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getGmailMessageId() {
        return gmailMessageId;
    }

    public Instant getDismissedAt() {
        return dismissedAt;
    }
}