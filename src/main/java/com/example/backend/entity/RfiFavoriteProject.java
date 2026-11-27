package com.example.backend.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * RfiFavoriteProject.java  (NEW FILE)
 * ---------------------------------------------------------------------
 * The ONE project each user has starred on the RFI page. When that user
 * opens RFI, this project is loaded automatically; with no favourite the
 * user has to pick a project manually.
 *
 * One row per user (unique username) -> starring another project simply
 * replaces the row. The table is created by Hibernate (ddl-auto=update).
 * ---------------------------------------------------------------------
 */
@Entity
@Table(
        name = "rfi_favorite_projects",
        uniqueConstraints = @UniqueConstraint(name = "uk_rfi_fav_project_user", columnNames = "username")
)
public class RfiFavoriteProject {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "username", nullable = false, length = 255)
    private String username;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    @PreUpdate
    protected void touch() {
        this.updatedAt = LocalDateTime.now();
    }

    public RfiFavoriteProject() {
    }

    public RfiFavoriteProject(String username, Long projectId) {
        this.username = username;
        this.projectId = projectId;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }

    public Long getProjectId() { return projectId; }
    public void setProjectId(Long projectId) { this.projectId = projectId; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}