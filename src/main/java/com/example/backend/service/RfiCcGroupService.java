package com.example.backend.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.dto.RfiCcGroupDto;
import com.example.backend.entity.EmailContactData;
import com.example.backend.entity.RfiCcGroup;
import com.example.backend.repository.RfiCcGroupRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Custom CC GROUPS: private to ONE user and ONE project (see {@link RfiCcGroup}).
 *
 * Every read and write is keyed by the logged-in username, so a user can never see, change or delete another
 * user's group (a foreign id simply answers 404). Small caps keep the table tiny:
 * 30 groups per user per project, 100 addresses per group, 60 characters per name.
 */
@Service
@Slf4j
public class RfiCcGroupService {

    private static final int MAX_GROUPS_PER_PROJECT = 30;
    private static final int MAX_EMAILS = 100;
    private static final int MAX_EMAIL_LENGTH = 254;
    private static final int MAX_NAME_LENGTH = 60;
    private static final int MAX_PROJECT_NAME_LENGTH = 200;
    private static final String DEFAULT_COLOR = "teal";
    private static final Set<String> COLORS =
            Set.of("teal", "blue", "violet", "rose", "amber", "emerald", "sky", "orange");

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<List<String>>() {
    };

    @Autowired
    private RfiCcGroupRepository repository;

    // ── Read ─────────────────────────────────────────────────────────────

    /** The user's groups of ONE project (A-Z). */
    @Transactional(readOnly = true)
    public List<RfiCcGroupDto> list(String username, String projectName) {
        String project = cleanProjectName(projectName);
        List<RfiCcGroupDto> out = new ArrayList<>();
        for (RfiCcGroup g : repository.findByUsernameAndProjectNameOrderByNameAsc(username, project)) {
            out.add(toDto(g));
        }
        return out;
    }

    /** All of the user's groups, every project (Settings overview). */
    @Transactional(readOnly = true)
    public List<RfiCcGroupDto> listAll(String username) {
        List<RfiCcGroupDto> out = new ArrayList<>();
        for (RfiCcGroup g : repository.findByUsernameOrderByProjectNameAscNameAsc(username)) {
            out.add(toDto(g));
        }
        return out;
    }

    // ── Write ────────────────────────────────────────────────────────────

    @Transactional
    public RfiCcGroupDto create(String username, RfiCcGroupDto request) {
        if (request == null) {
            throw bad("Nothing to save.");
        }
        String project = cleanProjectName(request.getProjectName());
        String name = cleanName(request.getName());
        List<String> emails = cleanList(request.getEmails());

        if (repository.countByUsernameAndProjectName(username, project) >= MAX_GROUPS_PER_PROJECT) {
            throw bad("You can have at most " + MAX_GROUPS_PER_PROJECT + " CC groups per project.");
        }
        if (repository.existsByUsernameAndProjectNameAndNameIgnoreCase(username, project, name)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "You already have a CC group called \"" + name + "\" on this project.");
        }

        RfiCcGroup row = new RfiCcGroup();
        row.setUsername(username);
        row.setProjectName(project);
        apply(row, name, emails, request);
        return saveRow(row);
    }

    @Transactional
    public RfiCcGroupDto update(String username, Long id, RfiCcGroupDto request) {
        if (request == null) {
            throw bad("Nothing to save.");
        }
        RfiCcGroup row = repository.findByIdAndUsername(id, username)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "CC group not found."));
        String name = cleanName(request.getName());
        List<String> emails = cleanList(request.getEmails());

        if (!name.equalsIgnoreCase(row.getName())
                && repository.existsByUsernameAndProjectNameAndNameIgnoreCase(username, row.getProjectName(), name)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "You already have a CC group called \"" + name + "\" on this project.");
        }
        apply(row, name, emails, request);   // the project of a group never changes
        return saveRow(row);
    }

    @Transactional
    public void delete(String username, Long id) {
        RfiCcGroup row = repository.findByIdAndUsername(id, username)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "CC group not found."));
        repository.delete(row);
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private void apply(RfiCcGroup row, String name, List<String> emails, RfiCcGroupDto request) {
        row.setName(name);
        row.setEmails(write(emails));
        row.setAutoSelect(Boolean.TRUE.equals(request.getAutoSelect()));
        String color = request.getColor() == null ? "" : request.getColor().trim().toLowerCase();
        row.setColor(COLORS.contains(color) ? color : DEFAULT_COLOR);
    }

    private RfiCcGroupDto saveRow(RfiCcGroup row) {
        try {
            return toDto(repository.saveAndFlush(row));
        } catch (DataIntegrityViolationException e) {
            // The same name was saved a moment ago (unique user + project + name).
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "You already have a CC group with that name on this project.");
        }
    }

    private static RfiCcGroupDto toDto(RfiCcGroup row) {
        RfiCcGroupDto dto = new RfiCcGroupDto();
        dto.setId(row.getId());
        dto.setProjectName(row.getProjectName());
        dto.setName(row.getName());
        dto.setEmails(parse(row.getEmails()));
        dto.setAutoSelect(Boolean.TRUE.equals(row.getAutoSelect()));
        dto.setColor(row.getColor() == null || row.getColor().isBlank() ? DEFAULT_COLOR : row.getColor());
        return dto;
    }

    private static List<String> parse(String json) {
        if (json == null || json.isBlank() || "[]".equals(json.trim())) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(MAPPER.readValue(json, LIST_TYPE));
        } catch (Exception e) {
            log.warn("CC group emails JSON could not be read; treating as empty: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    private static String write(List<String> list) {
        try {
            return MAPPER.writeValueAsString(list);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Could not save the group.");
        }
    }

    private static String cleanProjectName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw bad("Choose a project first.");
        }
        String name = raw.trim();
        if (name.length() > MAX_PROJECT_NAME_LENGTH) {
            throw bad("Project name is too long.");
        }
        return name;
    }

    private static String cleanName(String raw) {
        String name = raw == null ? "" : raw.trim().replaceAll("\\s+", " ");
        if (name.isEmpty()) {
            throw bad("Give the group a name.");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw bad("The group name can have at most " + MAX_NAME_LENGTH + " characters.");
        }
        return name;
    }

    /** Trimmed, lower-cased, validated, de-duplicated, A-Z. */
    private static List<String> cleanList(List<String> raw) {
        TreeSet<String> out = new TreeSet<>();
        if (raw != null) {
            for (String r : raw) {
                if (r == null || r.isBlank()) {
                    continue;
                }
                String email = EmailContactData.normalizeEmail(r);
                if (email.length() > MAX_EMAIL_LENGTH || !EmailContactData.isValidEmail(email)) {
                    throw bad("\"" + r.trim() + "\" is not a valid email address.");
                }
                out.add(email);
            }
        }
        if (out.size() > MAX_EMAILS) {
            throw bad("A CC group can have at most " + MAX_EMAILS + " addresses.");
        }
        return new ArrayList<>(out);
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}