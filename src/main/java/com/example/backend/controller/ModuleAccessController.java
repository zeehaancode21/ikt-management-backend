package com.example.backend.controller;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.repository.UserRepository;

/**
 * Who may use the RFI module (and at which level) and the Projects (Dashboard) module.
 *
 * RFI has THREE levels:  NONE (hidden + blocked) | VIEW_ONLY (can read RFIs, can change nothing) | ALL (full).
 *
 *   GET /api/module-access/me   any logged-in user ->
 *                               { "rfi": true|false, "rfiViewOnly": true|false, "projects": true|false }
 *                               rfi = may open the RFI module at all (true for VIEW_ONLY and ALL),
 *                               rfiViewOnly = true only for VIEW_ONLY.
 *   GET /api/module-access      OWNER only -> [{ id, rfi, rfiMode, projects }] for everyone with at least one switch on
 *                               rfiMode is "NONE" | "VIEW_ONLY" | "ALL"
 *   PUT /api/module-access/{id} OWNER only, body { "rfiMode": "NONE"|"VIEW_ONLY"|"ALL" } and/or { "projects": true|false }
 *                               (send only the field you want to change). The old { "rfi": true|false } still works
 *                               (true = ALL, false = NONE).
 *
 * Stored as boolean columns on the existing users row (rfi_access, rfi_view_only, projects_access).
 * Nothing else is kept.
 */
@RestController
@RequestMapping("/api/module-access")
public class ModuleAccessController {

    @Autowired
    private UserRepository userRepository;

    public record Grant(Long id, boolean rfi, String rfiMode, boolean projects) {}

    /** "NONE" | "VIEW_ONLY" | "ALL" from the two stored flags. */
    static String rfiModeOf(Boolean rfi, Boolean viewOnly) {
        if (!Boolean.TRUE.equals(rfi)) {
            return "NONE";
        }
        return Boolean.TRUE.equals(viewOnly) ? "VIEW_ONLY" : "ALL";
    }

    @GetMapping("/me")
    public Map<String, Boolean> me() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return Map.of("rfi", false, "rfiViewOnly", false, "projects", false);
        }
        boolean owner = auth.getAuthorities().stream().anyMatch(a -> "ROLE_OWNER".equals(a.getAuthority()));
        if (owner) {
            return Map.of("rfi", true, "rfiViewOnly", false, "projects", true);
        }
        return userRepository.findModuleAccessByUsername(auth.getName())
                .map(row -> {
                    boolean rfi = Boolean.TRUE.equals(row.getRfi());
                    return Map.of(
                            "rfi", rfi,
                            "rfiViewOnly", rfi && Boolean.TRUE.equals(row.getRfiViewOnly()),
                            "projects", Boolean.TRUE.equals(row.getProjects()));
                })
                .orElse(Map.of("rfi", false, "rfiViewOnly", false, "projects", false));
    }

    @GetMapping
    @PreAuthorize("hasRole('OWNER')")
    public List<Grant> listGrants() {
        return userRepository.findModuleGrants().stream()
                .map(r -> new Grant(
                        r.getId(),
                        Boolean.TRUE.equals(r.getRfi()),
                        rfiModeOf(r.getRfi(), r.getRfiViewOnly()),
                        Boolean.TRUE.equals(r.getProjects())))
                .toList();
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('OWNER')")
    public Map<String, Object> set(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        // RFI level: new "rfiMode" wins; the old boolean "rfi" is still understood.
        String mode = null;
        Object rawMode = body == null ? null : body.get("rfiMode");
        Object rawRfi = body == null ? null : body.get("rfi");
        if (rawMode != null) {
            mode = String.valueOf(rawMode).trim().toUpperCase();
            if (!mode.equals("NONE") && !mode.equals("VIEW_ONLY") && !mode.equals("ALL")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "rfiMode must be NONE, VIEW_ONLY or ALL");
            }
        } else if (rawRfi instanceof Boolean b) {
            mode = b ? "ALL" : "NONE";
        }

        Boolean projects = body != null && body.get("projects") instanceof Boolean p ? p : null;
        if (mode == null && projects == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Send { \"rfiMode\": \"NONE\"|\"VIEW_ONLY\"|\"ALL\" } and/or { \"projects\": true|false }");
        }

        Map<String, Object> result = new HashMap<>();
        result.put("id", id);
        if (mode != null) {
            boolean access = !mode.equals("NONE");
            boolean viewOnly = mode.equals("VIEW_ONLY");
            if (userRepository.setRfiLevel(id, access, viewOnly) == 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Employee not found");
            }
            result.put("rfi", access);
            result.put("rfiMode", mode);
        }
        if (projects != null) {
            if (userRepository.setProjectsAccess(id, projects) == 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Employee not found");
            }
            result.put("projects", projects);
        }
        return result;
    }
}