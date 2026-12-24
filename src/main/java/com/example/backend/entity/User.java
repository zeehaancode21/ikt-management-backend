package com.example.backend.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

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

@Entity
@Data
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "users", indexes = {
        // every request (JWT filter), login and role lookup finds a user by username
        @Index(name = "idx_users_username", columnList = "username")
})
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String username;
    private String email;

    // WRITE_ONLY: Jackson can deserialize it from request bodies (login, register)
    // but will NEVER serialize it into any response — password never leaks over the wire.
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String password;

    @Column(nullable = false)
    private String role = "USER";

    // RFI module access, switched on/off by the OWNER in Admin Console -> Access Control.
    // One tiny column on the existing users row (no new table). NULL / false = no access.
    // Owners never need it - they always have access.
    // @JsonIgnore: never read from or written to JSON (register returns a User; login binds one),
    // so it can only ever be changed through PUT /api/module-access/{id} by the OWNER.
    @JsonIgnore
    @Column(name = "rfi_access")
    private Boolean rfiAccess = false;

    // RFI "view only" switch (only meaningful while rfiAccess = true), set by the OWNER in
    // Admin Console -> Access Control. The three RFI levels are stored in two tiny columns:
    //     rfi_access = false/NULL                      -> NO ACCESS   (RFI module hidden + all RFI routes 403)
    //     rfi_access = true , rfi_view_only = false/NULL -> FULL ACCESS (everything the To/CC rules allow)
    //     rfi_access = true , rfi_view_only = true      -> VIEW ONLY   (can open and read RFIs, can change nothing)
    // Defaults to NULL/false, so every existing user keeps exactly the access they have today.
    // Run once if you use JPA_DDL_AUTO=none:  ALTER TABLE users ADD COLUMN rfi_view_only BOOLEAN NULL;
    @JsonIgnore
    @Column(name = "rfi_view_only")
    private Boolean rfiViewOnly = false;

    // Projects (Dashboard) access, switched on/off by the OWNER in Admin Console -> Access Control.
    // Same idea as rfiAccess: one tiny boolean column on the existing users row, no new table.
    // NULL / false = no access. Owners always have access.
    // Run once if you use JPA_DDL_AUTO=none:  ALTER TABLE users ADD COLUMN projects_access BOOLEAN NULL;
    @JsonIgnore
    @Column(name = "projects_access")
    private Boolean projectsAccess = false;

    // false = deactivated by the OWNER: cannot log in, all records are kept. NULL (old rows) = active.
    // @JsonIgnore: can only be changed through PUT /employees/{id}/active.
    // Run once if you use JPA_DDL_AUTO=none:  ALTER TABLE users ADD COLUMN active BOOLEAN NULL;
    @JsonIgnore
    @Column(name = "active")
    private Boolean active = true;

    @JsonIgnore
    public boolean isDeactivated() {
        return Boolean.FALSE.equals(active);
    }

    /** Blue: the colour every user starts with (the app's original look). */
    public static final String DEFAULT_THEME_COLOR = "#1a6cf0";

    // The colour this user picked for the side panel + accents (Theme colour in the header).
    // One small column on the existing users row (no new table). "#rrggbb"; NULL = blue.
    // Run once if you use JPA_DDL_AUTO=none:
    //   ALTER TABLE users ADD COLUMN theme_color VARCHAR(7) NULL DEFAULT '#1a6cf0';
    @JsonIgnore
    @Column(name = "theme_color", length = 7, columnDefinition = "VARCHAR(7) DEFAULT '#1a6cf0'")
    private String themeColor = DEFAULT_THEME_COLOR;

    /** Never null: an old row (NULL column) reads as the default blue. */
    public String getThemeColor() {
        return themeColor == null || themeColor.isBlank() ? DEFAULT_THEME_COLOR : themeColor;
    }
}