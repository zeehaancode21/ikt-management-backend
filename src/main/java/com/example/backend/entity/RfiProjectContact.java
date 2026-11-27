package com.example.backend.entity;

import java.time.LocalDateTime;

import org.hibernate.annotations.UpdateTimestamp;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The Send To / CC addresses saved for ONE project (RFI Settings -> Project Addresses).
 * SHARED: there is exactly one row per project and everybody with RFI access sees and edits the same one.
 *
 * Small on purpose (Railway database): one row per project, two short JSON arrays of lower-cased
 * addresses, who changed it last and when. A project with no addresses has no row at all.
 */
@Entity
@Table(name = "rfi_project_contacts",
        uniqueConstraints = @UniqueConstraint(name = "uk_rfi_project_contacts_project", columnNames = "project_name"))
@Data
@NoArgsConstructor
public class RfiProjectContact {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_name", nullable = false, length = 200)
    private String projectName;

    /** JSON array of Send To addresses, e.g. ["a@x.com","b@y.com"]. */
    @Column(name = "to_emails", columnDefinition = "TEXT")
    private String toEmails = "[]";

    /** JSON array of CC addresses. */
    @Column(name = "cc_emails", columnDefinition = "TEXT")
    private String ccEmails = "[]";

    @Column(name = "updated_by", length = 100)
    private String updatedBy;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}