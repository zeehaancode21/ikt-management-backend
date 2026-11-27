package com.example.backend.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.dto.RfiReplyTemplateDto;
import com.example.backend.entity.RfiReplyTemplate;
import com.example.backend.repository.RfiReplyTemplateRepository;

/**
 * Reusable reply / email SNIPPETS, private to ONE user (see {@link RfiReplyTemplate}).
 *
 * Every read and write is keyed by the logged-in username, so a user can never see, change or delete another
 * user's snippet (a foreign id simply answers 404). Small caps keep the table tiny:
 * 50 snippets per user, 80 characters per title, 4,000 characters per text.
 */
@Service
public class RfiReplyTemplateService {

    private static final int MAX_PER_USER = 50;
    private static final int MAX_TITLE = 80;
    private static final int MAX_BODY = 4000;

    @Autowired
    private RfiReplyTemplateRepository repository;

    @Transactional(readOnly = true)
    public List<RfiReplyTemplateDto> list(String username) {
        List<RfiReplyTemplateDto> out = new ArrayList<>();
        for (RfiReplyTemplate t : repository.findByUsernameOrderByTitleAsc(username)) {
            out.add(toDto(t));
        }
        return out;
    }

    @Transactional
    public RfiReplyTemplateDto create(String username, RfiReplyTemplateDto request) {
        if (request == null) {
            throw bad("Nothing to save.");
        }
        String title = cleanTitle(request.getTitle());
        String body = cleanBody(request.getBody());
        if (repository.countByUsername(username) >= MAX_PER_USER) {
            throw bad("You can save at most " + MAX_PER_USER + " templates. Delete one you no longer use.");
        }
        if (repository.existsByUsernameAndTitleIgnoreCase(username, title)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "You already have a template called \"" + title + "\".");
        }
        RfiReplyTemplate row = new RfiReplyTemplate();
        row.setUsername(username);
        row.setTitle(title);
        row.setBody(body);
        return saveRow(row);
    }

    @Transactional
    public RfiReplyTemplateDto update(String username, Long id, RfiReplyTemplateDto request) {
        if (request == null) {
            throw bad("Nothing to save.");
        }
        RfiReplyTemplate row = repository.findByIdAndUsername(id, username)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Template not found."));
        String title = cleanTitle(request.getTitle());
        String body = cleanBody(request.getBody());
        if (repository.existsByUsernameAndTitleIgnoreCaseAndIdNot(username, title, id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "You already have a template called \"" + title + "\".");
        }
        row.setTitle(title);
        row.setBody(body);
        return saveRow(row);
    }

    @Transactional
    public void delete(String username, Long id) {
        RfiReplyTemplate row = repository.findByIdAndUsername(id, username)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Template not found."));
        repository.delete(row);
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private RfiReplyTemplateDto saveRow(RfiReplyTemplate row) {
        try {
            return toDto(repository.saveAndFlush(row));
        } catch (DataIntegrityViolationException e) {
            // The same title was saved a moment ago (unique user + title).
            throw new ResponseStatusException(HttpStatus.CONFLICT, "You already have a template with that name.");
        }
    }

    private static RfiReplyTemplateDto toDto(RfiReplyTemplate row) {
        RfiReplyTemplateDto dto = new RfiReplyTemplateDto();
        dto.setId(row.getId());
        dto.setTitle(row.getTitle());
        dto.setBody(row.getBody());
        return dto;
    }

    private static String cleanTitle(String raw) {
        String title = raw == null ? "" : raw.replaceAll("\\p{Cntrl}", " ").trim().replaceAll("\\s+", " ");
        if (title.isEmpty()) {
            throw bad("Give the template a name.");
        }
        if (title.length() > MAX_TITLE) {
            throw bad("The template name can have at most " + MAX_TITLE + " characters.");
        }
        return title;
    }

    private static String cleanBody(String raw) {
        String body = raw == null ? "" : raw.replace("\r\n", "\n").trim();
        if (body.isEmpty()) {
            throw bad("The template text is empty.");
        }
        if (body.length() > MAX_BODY) {
            throw bad("The template text can have at most " + MAX_BODY + " characters.");
        }
        return body;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}