package com.example.backend.service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.backend.entity.Rfi;
import com.example.backend.entity.RfiInternalStage;
import com.example.backend.entity.RfiParticipantRole;
import com.example.backend.entity.RfiStatus;
import com.example.backend.entity.User;
import com.example.backend.repository.RfiEmailMessageRepository;
import com.example.backend.repository.RfiRepository;
import com.example.backend.repository.RfiStatusHistoryRepository;
import com.example.backend.repository.UserRepository;

/**
 * "My RFIs" - the list at the top of the Dashboard.
 *
 * Returns the RFIs (of ALL projects) the logged-in employee is part of, newest activity first
 * (drafts that are active and waiting for the Owner come first, newest of them first):
 *   TO    - the employee's email is on Rfi.recipientEmail (To)
 *   CC    - the employee's email is on Rfi.ccEmails (CC)
 *   FROM  - the employee's email is the From (sender) address, Rfi.senderEmail
 *   DRAFT - (Owners only) an ACTIVE draft waiting for the Owner (stage DRAFT_OWNER and status
 *           DRAFTING / INTERNAL_APPROVED) and the
 *           employee is not on its To / CC / From. Drafts waiting for the Owner are pinned to
 *           the top of the list (priority), whatever list the Owner is on.
 * If the employee is on more than one list the strongest wins: TO > CC > FROM > DRAFT.
 * "Has the employee" means the SAME thing it means everywhere else in the app: the email of the
 * employee's account (see RfiAccessService). Nothing new is stored.
 *
 * "Recently updated" = the newest of
 *   - the RFI's creation time,
 *   - the last reply received (Rfi.responseReceivedAt),
 *   - the last status change (rfi_status_history.changed_at),
 *   - the last email in or out (rfi_email_messages.message_date).
 * The last two come from two grouped queries for the WHOLE list (not one query per RFI).
 */
@Service
public class RfiMyListService {

    /** How many RFIs one call returns when the caller does not say. */
    public static final int DEFAULT_LIMIT = 100;

    /** Upper bound the controller enforces on ?limit= (each RFI carries its email body). */
    public static final int MAX_LIMIT = 300;

    @Autowired
    private RfiRepository rfiRepository;

    @Autowired
    private RfiStatusHistoryRepository statusHistoryRepository;

    @Autowired
    private RfiEmailMessageRepository emailMessageRepository;

    @Autowired
    private RfiAccessService rfiAccessService;

    @Autowired
    private UserRepository userRepository;

    /** Values of Rfi.viewerListRole besides TO / CC. */
    private static final String ROLE_FROM = "FROM";
    private static final String ROLE_DRAFT = "DRAFT";

    /**
     * A draft is ACTIVE (really waiting for the Owner) only in these two statuses - the same two
     * RfiServiceImpl#requireDraftOwner accepts before the Owner may edit / send it. Anything else that
     * still carries stage DRAFT_OWNER (already sent, closed, cancelled, reopened ...) is old, not active.
     */
    private static final List<RfiStatus> WAITING_FOR_OWNER = List.of(RfiStatus.DRAFTING, RfiStatus.INTERNAL_APPROVED);

    /**
     * @param username the logged-in user
     * @param limit    most RFIs to return (drafts waiting for the Owner first, then the most recently updated)
     * @return RFIs where the user is on To, CC or the From address, plus (Owners) the drafts waiting
     *         for them. Each one has lastUpdatedAt and viewerListRole ("TO" / "CC" / "FROM" / "DRAFT")
     *         filled in, and is annotated for the user exactly like the other RFI lists
     *         (participantRole, canModify, internalRole ...). Empty when the user is unknown
     *         (fails closed).
     */
    @Transactional(readOnly = true)
    public List<Rfi> getMyRfis(String username, int limit) {
        List<Rfi> mine = new ArrayList<>();
        if (username == null || username.isBlank()) {
            return mine;
        }

        User user = userRepository.findByUsername(username.trim()).orElse(null);
        if (user == null) {
            return mine;
        }
        String email = RfiAccessService.normalizeEmail(user.getEmail());
        boolean hasOwnerRole = user.getRole() != null && "OWNER".equalsIgnoreCase(user.getRole().trim());

        // id -> RFI, so an RFI found by two routes (e.g. On To AND a draft waiting for the Owner) is listed once.
        Map<Long, Rfi> found = new LinkedHashMap<>();

        // 1) To / CC / From. Cheap database pre-filter, then the exact check (a LIKE alone would
        //    let "an@x.com" match "joan@x.com").
        if (email != null) {
            for (Rfi rfi : rfiRepository.findMentioningEmail("%" + email + "%")) {
                RfiParticipantRole role = rfiAccessService.roleOfEmail(rfi, email);
                if (role == RfiParticipantRole.TO || role == RfiParticipantRole.CC) {
                    rfi.setViewerListRole(role.name());
                    found.put(rfi.getId(), rfi);
                } else if (email.equals(RfiAccessService.normalizeEmail(rfi.getSenderEmail()))) {
                    rfi.setViewerListRole(ROLE_FROM);
                    found.put(rfi.getId(), rfi);
                }
            }
        }

        // 2) Owner: drafts waiting for the Owner. An OWNER-role account sees every one of them (any
        //    Owner may send it - same rule as RfiAccessService); anybody else only the ones assigned
        //    to them. They are tracked in a set so they can be pinned to the top below.
        Set<Long> ownerDraftIds = new HashSet<>();
        String me = username.trim().toLowerCase(Locale.ROOT);
        for (Rfi rfi : rfiRepository.findAwaitingOwner(RfiInternalStage.DRAFT_OWNER, hasOwnerRole, me, WAITING_FOR_OWNER)) {
            ownerDraftIds.add(rfi.getId());
            if (!found.containsKey(rfi.getId())) {
                rfi.setViewerListRole(ROLE_DRAFT);
                found.put(rfi.getId(), rfi);
            }
        }

        mine.addAll(found.values());
        if (mine.isEmpty()) {
            return mine;
        }

        // 3) Latest activity of each RFI.
        Map<Long, LocalDateTime> latest = new HashMap<>();
        List<Long> ids = new ArrayList<>(mine.size());
        for (Rfi rfi : mine) {
            ids.add(rfi.getId());
            latest.put(rfi.getId(), newest(rfi.getCreatedAt(), rfi.getResponseReceivedAt()));
        }
        for (RfiStatusHistoryRepository.LastActivityRow row : statusHistoryRepository.findLastChangeByRfiIds(ids)) {
            latest.merge(row.getRfiId(), nullToMin(row.getLastAt()), RfiMyListService::newest);
        }
        for (RfiEmailMessageRepository.LastMessageRow row : emailMessageRepository.findLastMessageDateByRfiIds(ids)) {
            latest.merge(row.getRfiId(), nullToMin(row.getLastAt()), RfiMyListService::newest);
        }
        for (Rfi rfi : mine) {
            LocalDateTime at = latest.get(rfi.getId());
            rfi.setLastUpdatedAt(at);
            rfi.setLastUpdatedAtUtc(toUtcText(at));
        }

        // 4) Drafts waiting for the Owner first (priority), then newest activity first (id breaks ties, so
        //    the order is stable), then keep the first `limit`.
        mine.sort(Comparator
                .comparing((Rfi r) -> ownerDraftIds.contains(r.getId()) ? 0 : 1)
                .thenComparing(Rfi::getLastUpdatedAt, Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder()))
                .thenComparing(Rfi::getId, Comparator.reverseOrder()));
        List<Rfi> result = mine.size() > limit ? new ArrayList<>(mine.subList(0, limit)) : mine;

        // 5) Same per-viewer marking as every other RFI list (participantRole, canModify, receivedByViewer ...).
        rfiAccessService.annotate(result, username);
        return result;
    }

    /**
     * The server writes every date with LocalDateTime.now() / ZoneId.systemDefault() (no zone is stored),
     * so the instant is rebuilt with that SAME zone and sent as an explicit UTC time ("...Z"). The
     * browser then shows the right local time whatever zone the server runs in. Null when unknown.
     */
    private static String toUtcText(LocalDateTime value) {
        if (value == null || value.getYear() < 1971) {
            return null;
        }
        return value.atZone(ZoneId.systemDefault()).toInstant().toString();
    }

    /** The later of two timestamps; null-safe (null loses to anything). */
    private static LocalDateTime newest(LocalDateTime a, LocalDateTime b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.isAfter(b) ? a : b;
    }

    /** Map.merge rejects null values, so a (never expected) null date becomes the earliest possible one. */
    private static LocalDateTime nullToMin(LocalDateTime value) {
        return value == null ? LocalDateTime.MIN : value;
    }
}