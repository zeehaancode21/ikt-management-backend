package com.example.backend.controller;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.dto.RfiReplyTemplateDto;
import com.example.backend.service.RfiReplyTemplateService;

/**
 * Reusable reply / email templates (snippets): PRIVATE to the logged-in user.
 *
 *   GET    /api/rfi-settings/reply-templates        -> my templates (A-Z)
 *   POST   /api/rfi-settings/reply-templates        -> create   { title, body }
 *   PUT    /api/rfi-settings/reply-templates/{id}   -> replace  { title, body }
 *   DELETE /api/rfi-settings/reply-templates/{id}   -> delete
 *
 * Falls under the RFI module gate (WebConfig: /api/rfi-settings/**), like the other RFI settings.
 */
@RestController
@RequestMapping("/api/rfi-settings/reply-templates")
public class RfiReplyTemplateController {

    @Autowired
    private RfiReplyTemplateService service;

    private String currentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth.getName() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not authenticated");
        }
        return auth.getName();
    }

    @GetMapping
    public ResponseEntity<List<RfiReplyTemplateDto>> list() {
        return ResponseEntity.ok(service.list(currentUsername()));
    }

    @PostMapping
    public ResponseEntity<RfiReplyTemplateDto> create(@RequestBody RfiReplyTemplateDto body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(currentUsername(), body));
    }

    @PutMapping("/{id}")
    public ResponseEntity<RfiReplyTemplateDto> update(@PathVariable Long id, @RequestBody RfiReplyTemplateDto body) {
        return ResponseEntity.ok(service.update(currentUsername(), id, body));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        service.delete(currentUsername(), id);
        return ResponseEntity.noContent().build();
    }
}