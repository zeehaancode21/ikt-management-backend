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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.dto.RfiCcGroupDto;
import com.example.backend.service.RfiCcGroupService;

/**
 * Custom CC groups: PRIVATE to the logged-in user and to one project each.
 *
 *   GET    /api/rfi-settings/cc-groups?projectName=X   -> my groups of that project  (Create RFI form)
 *   GET    /api/rfi-settings/cc-groups/all             -> all my groups               (Settings overview)
 *   POST   /api/rfi-settings/cc-groups                 -> create   { projectName, name, emails[], autoSelect, color }
 *   PUT    /api/rfi-settings/cc-groups/{id}            -> replace  { name, emails[], autoSelect, color }
 *   DELETE /api/rfi-settings/cc-groups/{id}            -> delete
 *
 * Falls under the RFI module gate (WebConfig: /api/rfi-settings/**), like the other RFI settings.
 */
@RestController
@RequestMapping("/api/rfi-settings/cc-groups")
public class RfiCcGroupController {

    @Autowired
    private RfiCcGroupService service;

    private String currentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth.getName() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not authenticated");
        }
        return auth.getName();
    }

    @GetMapping
    public ResponseEntity<List<RfiCcGroupDto>> forProject(@RequestParam String projectName) {
        return ResponseEntity.ok(service.list(currentUsername(), projectName));
    }

    @GetMapping("/all")
    public ResponseEntity<List<RfiCcGroupDto>> all() {
        return ResponseEntity.ok(service.listAll(currentUsername()));
    }

    @PostMapping
    public ResponseEntity<RfiCcGroupDto> create(@RequestBody RfiCcGroupDto body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(currentUsername(), body));
    }

    @PutMapping("/{id}")
    public ResponseEntity<RfiCcGroupDto> update(@PathVariable Long id, @RequestBody RfiCcGroupDto body) {
        return ResponseEntity.ok(service.update(currentUsername(), id, body));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        service.delete(currentUsername(), id);
        return ResponseEntity.noContent().build();
    }
}