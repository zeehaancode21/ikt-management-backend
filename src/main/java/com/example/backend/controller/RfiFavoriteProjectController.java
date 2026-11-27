package com.example.backend.controller;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.backend.entity.ApiResponse;
import com.example.backend.service.RfiFavoriteProjectService;

/**
 * RfiFavoriteProjectController.java  (NEW FILE)
 * ---------------------------------------------------------------------
 * The logged-in user's favourite project for the RFI page.
 *   GET    /rfi-favorite-project               -> { projectId: 12 | null }
 *   PUT    /rfi-favorite-project { projectId } -> star it (replaces the old one)
 *   DELETE /rfi-favorite-project               -> un-star
 * Always scoped to the JWT user; no username is ever taken from the client.
 * Falls under SecurityConfig's anyRequest().authenticated(). Deliberately NOT
 * behind the RFI-module interceptor: it is a personal preference, so it also
 * works for "view only" RFI users.
 * ---------------------------------------------------------------------
 */
@RestController
@RequestMapping("/rfi-favorite-project")
public class RfiFavoriteProjectController {

    private final RfiFavoriteProjectService service;

    public RfiFavoriteProjectController(RfiFavoriteProjectService service) {
        this.service = service;
    }

    private String currentUsername() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }

    public record SetRequest(Long projectId) {
    }

    @GetMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> get() {
        return ResponseEntity.ok(ApiResponse.success(view(service.get(currentUsername()))));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> set(@RequestBody SetRequest body) {
        Long id = service.set(currentUsername(), body == null ? null : body.projectId());
        return ResponseEntity.ok(ApiResponse.success("Favourite project saved", view(id)));
    }

    @DeleteMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> clear() {
        service.clear(currentUsername());
        return ResponseEntity.ok(ApiResponse.success("Favourite project removed", view(null)));
    }

    // Map.of() rejects null values, so build it by hand.
    private static Map<String, Object> view(Long projectId) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("projectId", projectId);
        return m;
    }
}