package com.example.backend.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.dto.RfiBodySearchHitDto;
import com.example.backend.repository.RfiEmailMessageRepository;
import com.example.backend.repository.RfiRepository;

/**
 * "Search RFIs" with the "Body" switch on: which RFIs of ONE project have the typed text inside their emails.
 *
 * LOW MEMORY / FREE TIER: nothing new is stored (no index table, no cache). Two small queries read the emails
 * that are already in the database and return ONLY RFI ids (a few bytes each); the browser keeps the ids of the
 * last few searches. The text is length-limited and its % and _ characters are escaped, so a search can neither
 * match everything nor be made expensive on purpose.
 */
@Service
public class RfiBodySearchService {

    private static final int MIN_CHARS = 2;
    private static final int MAX_CHARS = 100;
    /** Most results a cross-project search returns (keeps the answer small). */
    private static final int MAX_HITS = 300;

    @Autowired
    private RfiEmailMessageRepository emailMessageRepository;

    @Autowired
    private RfiRepository rfiRepository;

    /** Cleans the typed text and turns it into a safe LIKE pattern (length-limited, % and _ escaped). */
    private static String buildPattern(String raw) {
        String text = raw == null ? "" : raw.replaceAll("[\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        if (text.length() < MIN_CHARS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Type at least " + MIN_CHARS + " characters to search inside the emails.");
        }
        if (text.length() > MAX_CHARS) {
            text = text.substring(0, MAX_CHARS).trim();
        }
        return "%" + text.toLowerCase(Locale.ROOT)
                .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    public List<Long> idsWithText(String projectName, String raw) {
        String pattern = buildPattern(raw);

        Set<Long> ids = new LinkedHashSet<>();
        ids.addAll(emailMessageRepository.findRfiIdsByTextInProject(projectName, pattern)); // every sent / received email
        ids.addAll(rfiRepository.findIdsByEmailBodyInProject(projectName, pattern));       // the RFI's own first email
        return new ArrayList<>(ids);
    }

    /**
     * Same search, but across ALL projects ("that RFI about the beam connection" - nobody remembers the project).
     * Returns small rows (RFI id, project, number, subject, status), newest RFI first, at most {@link #MAX_HITS}.
     * Nothing is stored; only ids are collected first and the rows of the newest {@link #MAX_HITS} ids are read.
     */
    public List<RfiBodySearchHitDto> searchAllProjects(String raw) {
        String pattern = buildPattern(raw);

        Set<Long> ids = new LinkedHashSet<>();
        ids.addAll(emailMessageRepository.findRfiIdsByTextAllProjects(pattern));
        ids.addAll(rfiRepository.findIdsByEmailBodyAllProjects(pattern));
        if (ids.isEmpty()) {
            return new ArrayList<>();
        }

        List<Long> newest = new ArrayList<>(ids);
        newest.sort(java.util.Comparator.reverseOrder());
        if (newest.size() > MAX_HITS) {
            newest = new ArrayList<>(newest.subList(0, MAX_HITS));
        }

        List<RfiBodySearchHitDto> out = new ArrayList<>();
        for (Object[] row : rfiRepository.findSearchHitRows(newest)) {
            out.add(new RfiBodySearchHitDto(
                    (Long) row[0],
                    (String) row[1],
                    (String) row[2],
                    (String) row[3],
                    row[4] == null ? null : row[4].toString()));
        }
        return out;
    }
}