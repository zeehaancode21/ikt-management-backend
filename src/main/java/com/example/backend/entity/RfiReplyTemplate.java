package com.example.backend.entity;

import java.time.LocalDateTime;

import org.hibernate.annotations.UpdateTimestamp;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A saved reply / email SNIPPET ("Please find the revised drawing attached").
 *
 * PRIVATE to ONE user: nobody else sees it. It is shown in the reply box of an RFI (Reply, Resubmit, Reopen) so
 * the wording does not have to be typed again. Small on purpose: one row per snippet, a short title and a short
 * text (no files, no formatting).
 */
@Entity
@Table(name = "rfi_reply_templates",
        uniqueConstraints = @UniqueConstraint(name = "uk_rfi_reply_templates_user_title",
                columnNames = {"username", "title"}),
        indexes = @Index(name = "idx_rfi_reply_templates_user", columnList = "username"))
@Data
@NoArgsConstructor
public class RfiReplyTemplate {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The owner of the snippet (login name). */
    @Column(name = "username", nullable = false, length = 100)
    private String username;

    /** The short name shown in the list, e.g. "Revised drawing attached". */
    @Column(name = "title", nullable = false, length = 80)
    private String title;

    /** The text that is put into the reply box. */
    @Column(name = "body", nullable = false, columnDefinition = "TEXT")
    private String body;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}