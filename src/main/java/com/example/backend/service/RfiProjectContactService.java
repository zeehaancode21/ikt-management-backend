package com.example.backend.service;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.dto.RfiProjectContactsDto;
import com.example.backend.entity.EmailContactData;
import com.example.backend.entity.RfiProjectContact;
import com.example.backend.repository.RfiProjectContactRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * CLIENT EMAIL addresses saved PER PROJECT and SHARED BY EVERYBODY with RFI access (RFI Settings ->
 * Project Addresses). Whatever one person saves for a project, every other person sees in Settings and in
 * the Create RFI "Project" tab - for the Send To picker AND the CC picker.
 *
 * ONE LIST, NO To / CC SPLIT. Which field an address is used in is decided in the Create RFI form.
 *
 * STORAGE / MEMORY (built for a small paid Railway database) - NO schema change
 *   - ONE small row per project in rfi_project_contacts (project_name is unique). The single list is kept
 *     in the existing to_emails column; cc_emails is always written as []. A project with no addresses
 *     has no row.
 *   - Rows saved by the earlier version (separate To and CC lists) are still read: both lists are merged
 *     into one on the way out, and become one list in to_emails the next time the project is saved.
 *   - Hard caps: 500 projects, 100 addresses per project, 254 chars per address.
 *   - Nothing is cached in memory. The Create RFI form asks for ONE project's row when the project changes.
 *   - Two people saving the same project at the same moment: the last save wins (it replaces the list).
 */
@Service
@Slf4j
public class RfiProjectContactService {

    private static final int MAX_PROJECTS = 500;
    private static final int MAX_EMAILS = 100;
    private static final int MAX_EMAIL_LENGTH = 254;
    private static final int MAX_PROJECT_NAME_LENGTH = 200;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<List<String>>() {
    };

    @Autowired
    private RfiProjectContactRepository repository;

    // ── Read ─────────────────────────────────────────────────────────────

    /** The saved client emails of one project (empty list when none). */
    @Transactional(readOnly = true)
    public RfiProjectContactsDto get(String projectName) {
        String name = cleanProjectName(projectName);
        return repository.findByProjectName(name)
                .map(RfiProjectContactService::toDto)
                .orElseGet(() -> RfiProjectContactsDto.of(name, new ArrayList<>(), null));
    }

    /** Every project that has saved emails, with the emails (projects A-Z). */
    @Transactional(readOnly = true)
    public List<RfiProjectContactsDto> all() {
        List<RfiProjectContactsDto> out = new ArrayList<>();
        for (RfiProjectContact row : repository.findAllOrdered()) {
            RfiProjectContactsDto dto = toDto(row);
            if (!dto.getEmails().isEmpty()) {
                out.add(dto);
            }
        }
        return out;
    }

    // ── Write ────────────────────────────────────────────────────────────

    /**
     * Replaces the project's email list in one go (what the Settings screen sends when you press Save).
     * An empty list = the project's row is deleted.
     *
     * Accepts "emails"; for older app versions that still send separate "to" / "cc" lists those are merged.
     */
    @Transactional
    public RfiProjectContactsDto save(String username, RfiProjectContactsDto request) {
        if (request == null) {
            throw bad("Nothing to save.");
        }
        String name = cleanProjectName(request.getProjectName());

        List<String> source;
        if (request.getEmails() != null) {
            source = request.getEmails();
        } else {
            source = new ArrayList<>();
            if (request.getTo() != null) {
                source.addAll(request.getTo());
            }
            if (request.getCc() != null) {
                source.addAll(request.getCc());
            }
        }
        List<String> emails = cleanList(source);

        RfiProjectContact row = repository.findByProjectName(name).orElse(null);
        if (emails.isEmpty()) {
            if (row != null) {
                repository.delete(row);
            }
            return RfiProjectContactsDto.of(name, emails, username);
        }
        if (row == null) {
            if (repository.count() >= MAX_PROJECTS) {
                throw bad("Emails can be saved for at most " + MAX_PROJECTS + " projects.");
            }
            row = new RfiProjectContact();
            row.setProjectName(name);
        }
        row.setToEmails(write(emails));
        row.setCcEmails("[]");
        row.setUpdatedBy(username);
        try {
            repository.saveAndFlush(row);
        } catch (DataIntegrityViolationException e) {
            // Someone else created this project's row at the very same moment (unique project_name).
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Someone else just saved emails for this project. Reload and try again.");
        }
        return RfiProjectContactsDto.of(name, emails, username);
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    /** Row -> response. Older rows with separate To / CC lists are merged into one list here. */
    private static RfiProjectContactsDto toDto(RfiProjectContact row) {
        TreeSet<String> merged = new TreeSet<>();
        merged.addAll(parse(row.getToEmails()));
        merged.addAll(parse(row.getCcEmails()));
        return RfiProjectContactsDto.of(row.getProjectName(), new ArrayList<>(merged), row.getUpdatedBy());
    }

    private static List<String> parse(String json) {
        if (json == null || json.isBlank() || "[]".equals(json.trim())) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(MAPPER.readValue(json, LIST_TYPE));
        } catch (Exception e) {
            log.warn("Project emails JSON could not be read; treating as empty: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    private static String write(List<String> list) {
        try {
            return MAPPER.writeValueAsString(list);
        } catch (Exception e) {
            // Never pretend it was saved.
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Could not save the emails.");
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
            throw bad("A project can have at most " + MAX_EMAILS + " email addresses.");
        }
        return new ArrayList<>(out);
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}