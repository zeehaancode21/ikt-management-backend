package com.example.backend.service;

import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.backend.entity.RfiFavoriteProject;
import com.example.backend.repository.RfiFavoriteProjectRepository;

/** RfiFavoriteProjectService.java (NEW FILE) - per-user favourite RFI project. */
@Service
public class RfiFavoriteProjectService {

    private final RfiFavoriteProjectRepository repository;

    public RfiFavoriteProjectService(RfiFavoriteProjectRepository repository) {
        this.repository = repository;
    }

    /** The caller's favourite project id, or null when none is set. */
    @Transactional(readOnly = true)
    public Long get(String username) {
        return repository.findByUsername(username).map(RfiFavoriteProject::getProjectId).orElse(null);
    }

    /** Star a project (replaces any previous favourite of this user). Returns the new favourite id. */
    @Transactional
    public Long set(String username, Long projectId) {
        if (projectId == null) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "projectId is required");
        }
        Optional<RfiFavoriteProject> existing = repository.findByUsername(username);
        RfiFavoriteProject row = existing.orElseGet(() -> new RfiFavoriteProject(username, projectId));
        row.setProjectId(projectId);
        repository.save(row);
        return projectId;
    }

    /** Remove the caller's favourite. Safe to call when none exists. */
    @Transactional
    public void clear(String username) {
        repository.deleteByUsername(username);
    }
}