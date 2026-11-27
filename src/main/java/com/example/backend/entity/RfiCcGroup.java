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
 * A custom CC GROUP (RFI Settings -> Email Address -> CC Groups).
 *
 * PRIVATE to ONE user AND ONE project: "my group called 'Structural team' on project X". Nobody else sees it
 * and it never shows on another project. In the Create RFI form it appears as a bubble in the CC area of that
 * project; picking the bubble (or dragging it onto the CC box) puts every member in CC. A group marked
 * {@code autoSelect} is put in CC automatically when the user starts an RFI for that project.
 *
 * Small on purpose: one row per group, the members as a short JSON array of lower-cased addresses.
 */
@Entity
@Table(name = "rfi_cc_groups",
        uniqueConstraints = @UniqueConstraint(name = "uk_rfi_cc_groups_user_project_name",
                columnNames = {"username", "project_name", "name"}),
        indexes = @Index(name = "idx_rfi_cc_groups_user_project", columnList = "username, project_name"))
@Data
@NoArgsConstructor
public class RfiCcGroup {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The owner of the group (login name). */
    @Column(name = "username", nullable = false, length = 100)
    private String username;

    @Column(name = "project_name", nullable = false, length = 200)
    private String projectName;

    /** The custom name the user gave the group. */
    @Column(name = "name", nullable = false, length = 60)
    private String name;

    /** JSON array of member addresses, e.g. ["a@x.com","b@y.com"]. */
    @Column(name = "emails", columnDefinition = "TEXT")
    private String emails = "[]";

    /** True = the group is put in CC automatically for a new RFI on this project. */
    @Column(name = "auto_select")
    private Boolean autoSelect = Boolean.FALSE;

    /** Bubble colour key (teal, blue, violet, rose, amber, emerald, sky, orange). */
    @Column(name = "color", length = 20)
    private String color = "teal";

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}