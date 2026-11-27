package com.example.backend.controller;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.dto.RfiProjectContactsDto;
import com.example.backend.service.RfiProjectContactService;

/**
 * Per-project CLIENT EMAIL list, SHARED by everybody who has RFI access (one list, no To / CC split;
 * the Create RFI form offers it as "Project" in both the Send To and the CC picker).
 *
 *   GET /api/rfi-settings/project-contacts?projectName=X   -> { projectName, emails[], updatedBy }  (Create RFI form)
 *   GET /api/rfi-settings/project-contacts/all             -> [{ projectName, emails[], updatedBy }] (Settings overview)
 *   PUT /api/rfi-settings/project-contacts  { projectName, emails[] } -> replaces the project's list
 *
 * (Responses also carry the legacy "to" / "cc" mirrors for older app versions - see RfiProjectContactsDto.)
 *
 * Falls under the RFI module gate (WebConfig: /api/rfi-settings/**): the owner and every employee with full
 * RFI access can read AND add emails; view-only people are refused by RfiModuleAccessInterceptor.
 */
@RestController
@RequestMapping("/api/rfi-settings/project-contacts")
public class RfiProjectContactsController {

    @Autowired
    private RfiProjectContactService service;

    private String currentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth.getName() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not authenticated");
        }
        return auth.getName();
    }

    @GetMapping
    public ResponseEntity<RfiProjectContactsDto> get(@RequestParam String projectName) {
        currentUsername();
        return ResponseEntity.ok(service.get(projectName));
    }

    @GetMapping("/all")
    public ResponseEntity<List<RfiProjectContactsDto>> all() {
        currentUsername();
        return ResponseEntity.ok(service.all());
    }

    @PutMapping
    public ResponseEntity<RfiProjectContactsDto> save(@RequestBody RfiProjectContactsDto body) {
        return ResponseEntity.ok(service.save(currentUsername(), body));
    }
}