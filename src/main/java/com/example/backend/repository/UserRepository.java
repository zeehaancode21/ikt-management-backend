package com.example.backend.repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import com.example.backend.entity.User;

public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByUsername(String username);

    Optional<User> findFirstByEmailIgnoreCase(String email);

    /**
     * Sets the RFI level in ONE statement (so the two flags can never disagree):
     *   NONE      -> rfiAccess=false, rfiViewOnly=false
     *   VIEW_ONLY -> rfiAccess=true , rfiViewOnly=true
     *   ALL       -> rfiAccess=true , rfiViewOnly=false
     * Returns rows changed (0 = no such user). Writes only these two columns.
     */
    @Transactional
    @Modifying
    @Query("UPDATE User u SET u.rfiAccess = :access, u.rfiViewOnly = :viewOnly WHERE u.id = :id")
    int setRfiLevel(@Param("id") Long id, @Param("access") boolean access, @Param("viewOnly") boolean viewOnly);


    interface ModuleAccessRow {
        Boolean getRfi();
        Boolean getRfiViewOnly();
        Boolean getProjects();
    }

    @Query("SELECT u.rfiAccess AS rfi, u.rfiViewOnly AS rfiViewOnly, u.projectsAccess AS projects FROM User u WHERE u.username = :username")
    Optional<ModuleAccessRow> findModuleAccessByUsername(@Param("username") String username);

    /** Only users with at least one switch on (a short list, not every employee). */
    interface ModuleGrantRow {
        Long getId();
        Boolean getRfi();
        Boolean getRfiViewOnly();
        Boolean getProjects();
    }

    @Query("SELECT u.id AS id, u.rfiAccess AS rfi, u.rfiViewOnly AS rfiViewOnly, u.projectsAccess AS projects FROM User u "
            + "WHERE u.rfiAccess = true OR u.projectsAccess = true")
    List<ModuleGrantRow> findModuleGrants();

    /** Returns rows changed (0 = no such user). Writes only this one column. */
    @Transactional
    @Modifying
    @Query("UPDATE User u SET u.projectsAccess = :allowed WHERE u.id = :id")
    int setProjectsAccess(@Param("id") Long id, @Param("allowed") boolean allowed);

    @Query("SELECT u.username FROM User u")
    List<String> findAllUsernames();

    /** Only the columns the employee list needs (no entity loading). */
    interface EmployeeRow {
        Long getId();
        String getUsername();
        String getEmail();
        String getRole();
        Boolean getActive();
    }

    @Query("SELECT u.id AS id, u.username AS username, u.email AS email, u.role AS role, u.active AS active FROM User u")
    List<EmployeeRow> findAllEmployeeRows();

    /** Same as above, without deactivated accounts. */
    @Query("SELECT u.id AS id, u.username AS username, u.email AS email, u.role AS role, u.active AS active "
            + "FROM User u WHERE u.active IS NULL OR u.active = true")
    List<EmployeeRow> findActiveEmployeeRows();

    /** Returns rows changed (0 = no such user). Writes only this one column. */
    @Transactional
    @Modifying
    @Query("UPDATE User u SET u.active = :active WHERE u.id = :id")
    int setActive(@Param("id") Long id, @Param("active") boolean active);

    @Query("SELECT u.username FROM User u WHERE u.role IN :roles")
    List<String> findUsernamesByRoles(@Param("roles") List<String> roles);

    interface NoteRow {
        String getContent();
        Timestamp getUpdatedAt();
    }

    @Query(value = "SELECT note_content AS content, note_updated_at AS updatedAt "
            + "FROM users WHERE username = :username LIMIT 1", nativeQuery = true)
    Optional<NoteRow> findNoteByUsername(@Param("username") String username);

    /** Returns rows changed (0 = no such user). */
    @Transactional
    @Modifying
    @Query(value = "UPDATE users SET note_content = :content, note_updated_at = :updatedAt "
            + "WHERE username = :username", nativeQuery = true)
    int saveNote(@Param("username") String username,
                 @Param("content") String content,
                 @Param("updatedAt") Timestamp updatedAt);

    /** Empty pad -> NULL both columns, so the note takes zero space. */
    @Transactional
    @Modifying
    @Query(value = "UPDATE users SET note_content = NULL, note_updated_at = NULL "
            + "WHERE username = :username", nativeQuery = true)
    int clearNote(@Param("username") String username);

    @Query(value = "SELECT task_content FROM users WHERE username = :username LIMIT 1", nativeQuery = true)
    Optional<String> findTasksByUsername(@Param("username") String username);

    /** content = null clears the list. Returns rows changed (0 = no such user). */
    @Transactional
    @Modifying
    @Query(value = "UPDATE users SET task_content = :content WHERE username = :username", nativeQuery = true)
    int saveTasks(@Param("username") String username, @Param("content") String content);

    /** The colour this login chose. Empty = no such user; NULL column is handled by the caller. */
    @Query("SELECT u.themeColor FROM User u WHERE u.username = :username")
    Optional<String> findThemeColorByUsername(@Param("username") String username);

    /** Returns rows changed (0 = no such user). Writes only this one column. */
    @Transactional
    @Modifying
    @Query("UPDATE User u SET u.themeColor = :color WHERE u.username = :username")
    int setThemeColor(@Param("username") String username, @Param("color") String color);
}