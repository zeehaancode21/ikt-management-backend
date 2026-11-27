package com.example.backend.service;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.Exception.ResourceNotFoundException;
import com.example.backend.dto.RfiInboxMessageDto;
import com.example.backend.dto.RfiInboxPageDto;
import com.example.backend.dto.RfiLinkEmailsResultDto;
import com.example.backend.entity.Rfi;
import com.example.backend.entity.RfiInboxDismissed;
import com.example.backend.entity.RfiStatus;
import com.example.backend.entity.User;
import com.example.backend.repository.RfiEmailMessageRepository;
import com.example.backend.repository.RfiInboxDismissedRepository;
import com.example.backend.repository.RfiRepository;
import com.example.backend.repository.UserRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * "Link from Inbox": when the client answers an RFI in a NEW email (not as a reply inside the RFI's
 * Gmail thread), "Check for Replies" can never find it. This service lets the person browse their
 * own inbox through a work-only filter and attach the right mail to the RFI, so the conversation
 * continues in the same RFI timeline.
 *
 * LOW MEMORY / LOW DATABASE COST (the reason this is built the way it is)
 *   - Filtering runs INSIDE Gmail (search query). We never download or scan the inbox.
 *   - One request = one page of headers + snippet (default 15 mails, ONE batched Gmail call).
 *   - Nothing is cached in memory and NOTHING is written to the database while browsing.
 *   - Only the mails the person ticks are stored, through the same path as a normal sync:
 *     reply text (quoted history cut, capped) + small attachment POINTERS. The files themselves
 *     stay in Gmail and are streamed on demand. One short DB transaction per linked mail; no
 *     connection is held while Gmail is being called (hikari pool is only 4).
 *   - Hard caps: page size, mails per link request, search text length, look-back window.
 *
 * WHOSE MAILBOX: always the CALLER's own Gmail (RFI Settings), never somebody else's. The caller
 * must be a participant of the RFI (sender / To / CC / Owner) and not view-only, so a stranger
 * can neither browse a mailbox nor attach mail to an RFI.
 *
 * THE THREE LISTS (they never overlap). "People on my RFIs" and "Same company" follow the ONE RFI selected on
 * the right of the Inbox tab (default = the newest RFI that can take mail); "Everyone else" is global and
 * uses no selected RFI. "People on the RFI" = the To / CC addresses of that RFI.
 *   PARTICIPANTS - "People on my RFIs": mail that reaches MY mailbox and has one of those people in From, To or CC
 *   DOMAIN       - "Same company": mail from people of OUR OWN company (domain of the employee accounts,
 *                  profiles, old addresses, RFI Settings, the people RFIs are sent from and the internal RFIs'
 *                  To / CC; free-mail providers such as gmail.com are matched by exact address instead),
 *                  EXCEPT mail that already belongs to "People on my RFIs"
 *   ANYONE       - shown on screen as "Everyone else": every other mail that reaches my mailbox in the chosen
 *                  period = not from our company and not involving the people (From / To / CC) of any RFI of
 *                  the project.
 *                  A search is optional.
 *   In ALL three lists, mail that is already associated with an RFI is never shown: the mail itself is
 *   stored, its Gmail thread is an RFI thread, its subject is the subject of an existing RFI, or its
 *   subject carries the number of an existing RFI of that project (e.g. "Project-RFI#051-...").
 *   Also never shown in any list: mail the person removed with the "Remove" button (rfi_inbox_dismissed,
 *   one row per user + Gmail message id; the mail itself stays untouched in Gmail).
 *   Always hidden (Gmail side): Promotions, Social, Forums, chats, your own sent mail and drafts.
 *   Always hidden (server side, unless the people of the RFI are on it): newsletters (List-Unsubscribe /
 *   Precedence: bulk), auto-replies, and no-reply / mailer-daemon style senders.
 */
@Service
@Slf4j
public class RfiInboxLinkService {

    public enum Scope { PARTICIPANTS, DOMAIN, ANYONE }

    /** Free-mail providers: one shared domain is NOT "the same company". */
    private static final Set<String> PUBLIC_DOMAINS = Set.of(
            "gmail.com", "googlemail.com", "yahoo.com", "yahoo.in", "yahoo.co.in", "ymail.com",
            "outlook.com", "hotmail.com", "live.com", "msn.com", "icloud.com", "me.com", "aol.com",
            "proton.me", "protonmail.com", "rediffmail.com", "gmx.com", "mail.com", "zoho.com");

    private static final Pattern NO_REPLY_LOCAL_PART = Pattern.compile(
            "(?i)(no-?reply|do-?not-?reply|mailer-daemon|postmaster|newsletter|bounce)");

    // Only plain, safe address characters may reach the Gmail query string.
    private static final Pattern SAFE_ADDRESS = Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+");

    private static final Pattern GMAIL_ID = Pattern.compile("[A-Za-z0-9_\\-]{6,64}");

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    @Autowired
    private RfiRepository rfiRepository;

    @Autowired
    private RfiEmailMessageRepository emailMessageRepository;

    @Autowired
    private GmailEmailService emailService;

    @Autowired
    private RfiAccessService rfiAccessService;

    @Autowired
    private RfiSettingsService rfiSettingsService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RfiGmailSyncService rfiGmailSyncService;

    @Autowired
    private RfiInboxMessageReader messageReader;

    @Autowired
    private RfiInboxDismissedRepository dismissedRepository;

    @Autowired
    private com.example.backend.repository.RfiCompanyEmailRepository companyEmailRepository;

    /**
     * "Everyone else" shows ALL other mail. Set app.rfi.inbox.anyone-hide-promotions=true to also hide
     * Gmail's Promotions / Social / Forums tabs, newsletters, auto-replies and no-reply senders there.
     */
    @Value("${app.rfi.inbox.anyone-hide-promotions:false}")
    private boolean anyoneHidePromotions = false;

    /** Extra company domains (comma separated), on top of the ones found from employee accounts. Optional. */
    @Value("${app.rfi.inbox.company-domains:}")
    private String extraCompanyDomains = "";

    /** Mails per page. Small on purpose: this is what bounds memory and Gmail work per click. */
    @Value("${app.rfi.inbox.page-size:15}")
    private int pageSize = 15;

    /** Mails that may be linked in one request. */
    @Value("${app.rfi.inbox.link-max:10}")
    private int linkMax = 10;

    /** Most To / CC people of the selected RFI placed in ONE Gmail query (the header check uses all of them). */
    private static final int MAX_PEOPLE = 40;

    /** Most emails that may be removed from the Inbox tab in one request. */
    private static final int DISMISS_MAX = 50;

    /** RFIs that have no email thread yet / are finished off: nothing can be added to them. */
    private static final Set<RfiStatus> NOT_LINKABLE =
            java.util.EnumSet.of(RfiStatus.DRAFT, RfiStatus.DRAFTING, RfiStatus.INTERNAL_APPROVED, RfiStatus.CANCELLED);

    /** Gmail pages read for one click, because mails already linked to an RFI are filtered out afterwards. */
    private static final int MAX_PAGES_PER_REQUEST = 4;

    /** Most addresses / domains that may be left out in ONE Gmail query (keeps the query short). */
    private static final int MAX_EXCLUDED_ADDRESSES = 100;

    /** Furthest look-back the user can ask for. */
    @Value("${app.rfi.inbox.max-days:180}")
    private int maxDays = 180;

    // ── Mailbox of the caller ────────────────────────────────────────────

    private static final class Mailbox {
        final Long userId;
        final String username;
        final String refreshToken;
        final String clientId;
        final String clientSecret;
        final String email;

        Mailbox(Long userId, String username, String refreshToken, String clientId, String clientSecret, String email) {
            this.userId = userId;
            this.username = username;
            this.refreshToken = refreshToken;
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.email = email;
        }
    }

    private Mailbox mailboxOf(String username) {
        if (username == null || username.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Login required");
        }
        User user = userRepository.findByUsername(username.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "No account found for " + username));
        if (!rfiSettingsService.hasValidSettings(user.getId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Connect your Gmail in RFI Settings first (email, Client ID, Client Secret and token). "
                            + "Link from Inbox reads YOUR OWN inbox.");
        }
        return new Mailbox(user.getId(), username.trim(),
                rfiSettingsService.getDecryptedToken(user.getId()),
                rfiSettingsService.getGmailClientId(user.getId()),
                rfiSettingsService.getDecryptedClientSecret(user.getId()),
                rfiSettingsService.getGmailEmail(user.getId()));
    }

    private Rfi loadLinkableRfi(Long rfiId, String username) {
        Rfi rfi = rfiRepository.findById(rfiId)
                .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));
        if (rfi.isInAppOnly()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "This RFI is in-app only (no email), so there is no email thread to add mail to.");
        }
        if (NOT_LINKABLE.contains(rfi.getStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Emails can't be added to an RFI that is a draft or cancelled.");
        }
        // 403 for view-only people and for anyone who is not sender / To / CC / Owner of this RFI.
        rfiAccessService.requireParticipant(rfi, username);
        return rfi;
    }

    /**
     * People the owner switched to RFI "View only" may not read mail through the app (the per-RFI
     * list already refuses them; the project list and the single-mail view did not).
     */
    private void requireNotViewOnly(String username) {
        if (rfiAccessService.isViewOnly(username)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    com.example.backend.security.RfiModuleAccessInterceptor.VIEW_ONLY_MESSAGE);
        }
    }

    // ── 1. Browse (read-only, nothing stored) ────────────────────────────

    public RfiInboxPageDto listInbox(Long rfiId, String username, String scopeRaw, String search,
                                     Integer days, String pageToken) {
        Rfi rfi = loadLinkableRfi(rfiId, username);
        Mailbox box = mailboxOf(username);

        Scope scope = parseScope(scopeRaw);
        String text = cleanSearch(search);
        int lookBack = Math.max(1, Math.min(maxDays, days != null ? days : 30));

        return browse(box, withoutOwn(safeParticipants(rfi), box), scope, text, true, lookBack, pageToken, MAX_PEOPLE);
    }

    /**
     * "Inbox" tab: the same filtered, never-linked mail list, but for a whole PROJECT instead of one RFI.
     * "People" = everyone on the To / CC list of the RFIs in this project that the caller may add mail to.
     * The mail is later dropped on one of those RFIs (POST .../{id}/inbox-emails/attach).
     */
    public RfiInboxPageDto listProjectInbox(String projectName, String username, String scopeRaw, String search,
                                            Integer days, String pageToken, Long rfiId, Boolean searchBody) {
        requireNotViewOnly(username);
        Mailbox box = mailboxOf(username);
        Scope scope = parseScope(scopeRaw);
        String text = cleanSearch(search);
        boolean inBody = Boolean.TRUE.equals(searchBody);
        int lookBack = Math.max(1, Math.min(maxDays, days != null ? days : 30));

        // "People on my RFIs" and "Same company" follow the ONE RFI selected on screen (default = the newest RFI
        // that can take mail), so "Same company" can leave out exactly what "People on my RFIs" shows.
        // "Everyone else" does not use the selected RFI (see below).
        List<Rfi> eligible = eligibleRfis(projectName, username);
        if (scope == Scope.ANYONE) {
            // "Everyone else" is global: no RFI is selected for it. It only leaves out your own company and the
            // people (From / To / CC) of the RFIs of this project, i.e. whatever the other two lists can show.
            Set<String> everyone = new LinkedHashSet<>();
            for (Rfi r : eligible) {
                everyone.addAll(withoutOwn(safeParticipants(r), box));
            }
            return browse(box, everyone, scope, text, inBody, lookBack, pageToken, MAX_PEOPLE);
        }
        Rfi picked = null;
        if (rfiId != null) {
            for (Rfi r : eligible) {
                if (rfiId.equals(r.getId())) {
                    picked = r;
                    break;
                }
            }
            if (picked == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "That RFI is not part of this project or cannot take mail.");
            }
        } else {
            for (Rfi r : eligible) { // same default as the screen: the newest RFI
                if (picked == null || r.getId() > picked.getId()) {
                    picked = r;
                }
            }
        }
        Set<String> participants = picked != null ? withoutOwn(safeParticipants(picked), box) : new LinkedHashSet<>();
        return browse(box, participants, scope, text, inBody, lookBack, pageToken, MAX_PEOPLE);
    }

    /**
     * My own address may sit on an RFI's To / CC. It must never count as "a person on the RFI": every mail in
     * my mailbox is addressed to me, so it would pull the WHOLE inbox into "People on my RFIs".
     */
    private static Set<String> withoutOwn(Set<String> people, Mailbox box) {
        Set<String> out = new LinkedHashSet<>(people);
        String own = RfiAccessService.normalizeEmail(box.email);
        if (own != null) {
            out.remove(own);
        }
        return out;
    }

    /** True when any of the people is in the mail's From, To or CC. */
    private static boolean involves(Set<String> people, GmailEmailService.InboxMessageMeta m) {
        if (people.isEmpty()) {
            return false;
        }
        for (String list : new String[] {m.from(), m.to(), m.cc()}) {
            for (String email : RfiAccessService.parseEmails(list)) {
                if (people.contains(email)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** RFIs of the project the caller is allowed to add inbox mail to (same rule the screen uses). */
    private List<Rfi> eligibleRfis(String projectName, String username) {
        List<Rfi> all = rfiRepository.findByProjectNameOrderByIdAsc(projectName);
        rfiAccessService.annotate(all, username); // fills canModify (false for view-only people)
        List<Rfi> out = new ArrayList<>();
        for (Rfi r : all) {
            if (isLinkable(r)) {
                out.add(r);
            }
        }
        return out;
    }

    /** Not in-app only, caller may modify it, and it is already out of draft (has an email thread). */
    private static boolean isLinkable(Rfi r) {
        return !r.isInAppOnly() && r.isCanModify() && !NOT_LINKABLE.contains(r.getStatus());
    }

    private RfiInboxPageDto browse(Mailbox box, Set<String> participants, Scope scope, String text, boolean searchBody, int lookBack,
                                   String pageToken, int maxPeople) {
        // "Same company" and "Anyone" both need to know who is OUR company.
        Company company = scope == Scope.PARTICIPANTS ? Company.EMPTY : companyOf(box);
        QueryPlan plan = buildQuery(scope, participants, text, searchBody, lookBack, maxPeople, company);

        String ownEmail = RfiAccessService.normalizeEmail(box.email);

        // Mails that are ALREADY part of an RFI (the mail itself is stored, or its Gmail thread is an
        // RFI thread) are never offered: they are handled by "Check for Replies" / already in the app.
        // Filtering happens after Gmail returns a page, so keep reading a few more pages until we
        // have a useful number of mails (bounded - Gmail work per click stays small).
        List<GmailEmailService.InboxMessageMeta> kept = new ArrayList<>();
        // Why mails were left out (only for the log line below, so a missing mail can be explained).
        int scanned = 0, dOwn = 0, dCompany = 0, dOnRfi = 0, dNotOnRfi = 0, dNotCompany = 0, dBulk = 0, dLinked = 0, dThread = 0,
                dSubject = 0, dDismissed = 0;
        String token = pageToken;
        String nextToken = null;
        for (int fetched = 0; fetched < MAX_PAGES_PER_REQUEST; fetched++) {
            GmailEmailService.InboxMetaPage page;
            try {
                page = emailService.listInboxPage(box.refreshToken, box.clientId, box.clientSecret,
                        plan.query, token, pageSize);
            } catch (Exception e) {
                markInvalidIfExpired(box, e);
                throw RfiErrors.build(HttpStatus.BAD_GATEWAY, "Could not read your inbox", e);
            }
            nextToken = page.nextPageToken();

            // 1) not-personal / not-bulk filter on the headers we already have
            List<GmailEmailService.InboxMessageMeta> candidates = new ArrayList<>();
            for (GmailEmailService.InboxMessageMeta m : page.items()) {
                scanned++;
                String fromEmail = RfiAccessService.normalizeEmail(m.from());
                if (fromEmail != null && fromEmail.equals(ownEmail)) {
                    dOwn++;
                    continue; // own mail
                }
                // Does one of the people of the selected RFI appear in From / To / CC?
                boolean onRfi = involves(participants, m);
                if (scope == Scope.PARTICIPANTS && !onRfi) {
                    dNotOnRfi++;
                    continue; // Gmail's search is a little loose (display names): keep only real matches
                }
                if (scope != Scope.PARTICIPANTS && onRfi) {
                    dOnRfi++;
                    continue; // it belongs to "People on my RFIs", so it is not shown here
                }
                boolean ours = fromEmail != null && company.contains(fromEmail);
                if (scope == Scope.ANYONE && ours) {
                    dCompany++;
                    continue; // "Everyone else" = not our own company ...
                }
                if (scope == Scope.DOMAIN && !ours) {
                    dNotCompany++;
                    continue; // "Same company" = our own company only
                }
                boolean hideBulk = scope != Scope.ANYONE || anyoneHidePromotions;
                if (hideBulk && !onRfi && (m.bulk() || isNoReply(fromEmail))) {
                    dBulk++;
                    continue; // newsletter / auto-reply / no-reply sender
                }
                candidates.add(m);
            }

            // 2) drop everything already associated with ANY RFI (3 small queries for the whole page)
            Set<String> msgIds = new LinkedHashSet<>();
            Set<String> threadIds = new LinkedHashSet<>();
            for (GmailEmailService.InboxMessageMeta m : candidates) {
                msgIds.add(m.messageId());
                if (m.threadId() != null && !m.threadId().isBlank()) {
                    threadIds.add(m.threadId());
                }
            }
            Set<String> usedMessages = new HashSet<>();
            Set<String> usedThreads = new HashSet<>();
            if (!msgIds.isEmpty()) {
                for (Object[] row : emailMessageRepository.findLinkedRfis(msgIds)) {
                    usedMessages.add((String) row[0]);
                }
            }
            if (!threadIds.isEmpty()) {
                usedThreads.addAll(emailMessageRepository.findStoredThreadIds(threadIds));
                usedThreads.addAll(rfiRepository.findRfiThreadIds(threadIds));
            }
            Set<String> associated = associatedBySubject(candidates);
            // mails this person removed with the "Remove" button never come back (one query per page)
            Set<String> dismissed = new HashSet<>();
            if (!msgIds.isEmpty()) {
                dismissed.addAll(dismissedRepository.findDismissedAmong(box.userId, msgIds));
            }
            for (GmailEmailService.InboxMessageMeta m : candidates) {
                if (dismissed.contains(m.messageId())) {
                    dDismissed++;
                    continue;
                }
                if (usedMessages.contains(m.messageId())) {
                    dLinked++;
                    continue;
                }
                if (m.threadId() != null && usedThreads.contains(m.threadId())) {
                    dThread++;
                    continue;
                }
                if (associated.contains(m.messageId())) {
                    dSubject++;
                    continue; // already belongs to an RFI (its subject / RFI number says so)
                }
                kept.add(m);
            }

            if (nextToken == null || kept.size() >= pageSize) {
                break;
            }
            token = nextToken;
        }

        log.info("Inbox {} for {}: scanned {} mail(s), showing {}; left out: own={}, company={}, onRfi={}, notOnRfi={}, "
                        + "notCompany={}, bulk={}, removedByUser={}, linkedMail={}, rfiThread={}, rfiSubject={}; "
                        + "company domains={}, company addresses={}",
                scope, box.username, scanned, kept.size(), dOwn, dCompany, dOnRfi, dNotOnRfi, dNotCompany, dBulk,
                dDismissed, dLinked, dThread, dSubject, company.domains, company.addresses.size());

        // Everything left is free: not stored under any RFI and not inside any RFI's thread.
        List<RfiInboxPageDto.Item> items = new ArrayList<>();
        for (GmailEmailService.InboxMessageMeta m : kept) {
            String fromEmail = RfiAccessService.normalizeEmail(m.from());
            RfiInboxPageDto.Item item = new RfiInboxPageDto.Item();
            item.setMessageId(m.messageId());
            item.setThreadId(m.threadId());
            item.setFromName(displayName(m.from(), fromEmail));
            item.setFromEmail(fromEmail);
            item.setTo(m.to());
            item.setSubject(m.subject() != null ? m.subject() : "(no subject)");
            item.setSnippet(m.snippet());
            item.setDate(m.date() != null ? m.date().format(ISO) : null);
            item.setLikelyHasAttachments(m.likelyHasAttachments());
            item.setFromParticipant(fromEmail != null && participants.contains(fromEmail));
            items.add(item);
        }

        RfiInboxPageDto dto = new RfiInboxPageDto();
        dto.setItems(items);
        dto.setNextPageToken(nextToken);
        dto.setAppliedScope(plan.appliedScope.name());
        dto.setAppliedFilterText(plan.description);
        return dto;
    }

    // ── 1b. Read ONE mail in full (View window; read-only, nothing stored) ──

    /**
     * The full text of one mail of the CALLER's own mailbox, so the Inbox tab's "View" window can show
     * the real body instead of Gmail's short snippet. Same rules as the list: your own Gmail only.
     */
    public RfiInboxMessageDto readMessage(String username, String messageId) {
        requireNotViewOnly(username);
        String id = messageId != null ? messageId.trim() : "";
        if (!GMAIL_ID.matcher(id).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid email id.");
        }
        Mailbox box = mailboxOf(username);
        try {
            return messageReader.read(id, box.refreshToken, box.clientId, box.clientSecret);
        } catch (Exception e) {
            markInvalidIfExpired(box, e);
            if (e instanceof com.google.api.client.googleapis.json.GoogleJsonResponseException g
                    && g.getStatusCode() == 404) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This email is no longer in your inbox.");
            }
            log.warn("Inbox view: could not read Gmail message {} for {}: {}", id, username, e.getMessage());
            throw RfiErrors.build(HttpStatus.BAD_GATEWAY, "Could not read this email", e);
        }
    }

    // ── 1c. Remove mails from the Inbox tab for good ─────────────────────

    /**
     * "Remove" button: the person does not need these mails, so they are never offered again in ANY of the
     * three lists. Only the Gmail message id is stored (per user); nothing is changed in Gmail.
     *
     * @return how many of the given mails are now hidden (already-hidden ones count too)
     */
    public int dismissMessages(String username, List<String> messageIds) {
        requireNotViewOnly(username);
        if (username == null || username.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Login required");
        }
        User user = userRepository.findByUsername(username.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "No account found for " + username));

        Set<String> ids = new LinkedHashSet<>();
        if (messageIds != null) {
            for (String id : messageIds) {
                if (id != null && GMAIL_ID.matcher(id.trim()).matches()) {
                    ids.add(id.trim());
                }
            }
        }
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick at least one email to remove.");
        }
        if (ids.size() > DISMISS_MAX) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "You can remove at most " + DISMISS_MAX + " emails at a time.");
        }

        Set<String> already = new HashSet<>(dismissedRepository.findDismissedAmong(user.getId(), ids));
        for (String id : ids) {
            if (already.contains(id)) {
                continue;
            }
            try {
                dismissedRepository.save(new RfiInboxDismissed(user.getId(), id));
            } catch (DataIntegrityViolationException duplicate) {
                // removed twice at the same moment (double click): it is hidden either way
            }
        }
        log.info("Inbox: {} removed {} email(s) from the Inbox tab", username, ids.size());
        return ids.size();
    }

    // ── 2. Link the chosen mails to the RFI ──────────────────────────────

    public RfiLinkEmailsResultDto linkMessages(Long rfiId, String username, List<String> messageIds) {
        Rfi rfi = loadLinkableRfi(rfiId, username);
        Mailbox box = mailboxOf(username);

        Set<String> ids = new LinkedHashSet<>();
        if (messageIds != null) {
            for (String id : messageIds) {
                if (id != null && GMAIL_ID.matcher(id.trim()).matches()) {
                    ids.add(id.trim());
                }
            }
        }
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick at least one email to add.");
        }
        if (ids.size() > linkMax) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "You can add at most " + linkMax + " emails at a time.");
        }

        RfiLinkEmailsResultDto result = new RfiLinkEmailsResultDto();
        result.setRequested(ids.size());

        // Already stored? (one query). A Gmail message can only be stored once in the whole app.
        Map<String, String> storedUnder = new HashMap<>();
        for (Object[] row : emailMessageRepository.findLinkedRfis(ids)) {
            storedUnder.put((String) row[0], (String) row[2]);
        }

        int linkedCount = 0;
        for (String id : ids) {
            if (storedUnder.containsKey(id)) {
                String where = storedUnder.get(id);
                result.getSkipped().add(new RfiLinkEmailsResultDto.Skipped(id,
                        "Already added" + (where != null ? " (" + where + ")" : "")));
                continue;
            }

            // Phase 1 - Gmail only, no database connection held.
            GmailFetchedMessage msg;
            try {
                msg = emailService.fetchMessageById(id, box.refreshToken, box.clientId, box.clientSecret);
            } catch (Exception e) {
                if (RfiErrors.isInvalidGrant(e)) {
                    markInvalidIfExpired(box, e);
                    throw RfiErrors.build(HttpStatus.BAD_GATEWAY, "Could not read your inbox", e);
                }
                log.warn("Link from inbox: could not read Gmail message {} for RFI {}: {}", id, rfi.getRfiNumber(), e.getMessage());
                result.getSkipped().add(new RfiLinkEmailsResultDto.Skipped(id, "Could not read this email from Gmail"));
                continue;
            }

            // Phase 2 - one short transaction (inside the sync service).
            boolean stored = rfiGmailSyncService.importLinkedMessage(rfiId, msg, box.userId, box.username, box.email);
            if (stored) {
                linkedCount++;
            } else {
                result.getSkipped().add(new RfiLinkEmailsResultDto.Skipped(id, "Already part of this RFI's conversation"));
            }
        }

        result.setLinked(linkedCount);
        result.setUpdatedRfi(rfiRepository.findById(rfiId).orElse(rfi));
        log.info("Link from inbox: {} linked {}/{} email(s) to RFI {}", username, linkedCount, ids.size(), rfi.getRfiNumber());
        return result;
    }

    // ── Query building ───────────────────────────────────────────────────

    private static final class QueryPlan {
        final String query;
        final Scope appliedScope;
        final String description;

        QueryPlan(String query, Scope appliedScope, String description) {
            this.query = query;
            this.appliedScope = appliedScope;
            this.description = description;
        }
    }

    private QueryPlan buildQuery(Scope scope, Set<String> participants, String text, boolean searchBody, int days, int maxPeople,
                                 Company company) {
        long after = Instant.now().minusSeconds(days * 86_400L).getEpochSecond();

        // Gmail drops all of this for us, so none of it is ever downloaded:
        boolean everyone = scope == Scope.ANYONE && !anyoneHidePromotions;
        StringBuilder q = new StringBuilder(everyone
                ? "-from:me -in:sent -in:drafts -in:chats"
                : "-from:me -in:sent -in:drafts -in:chats -category:promotions -category:social -category:forums");
        q.append(" after:").append(after);

        List<String> people = new ArrayList<>(participants);
        if (people.size() > maxPeople) {
            people = people.subList(0, maxPeople);
        }
        String peopleList = String.join(" OR ", people);

        String who;
        if (scope == Scope.ANYONE) {
            // Everyone ELSE: not our own company, and nobody of the selected RFI in From / To / CC.
            // (Checked again on the headers.)
            List<String> companyClauses = company.clauses();
            if (companyClauses.size() > MAX_EXCLUDED_ADDRESSES) {
                companyClauses = companyClauses.subList(0, MAX_EXCLUDED_ADDRESSES);
            }
            if (!companyClauses.isEmpty()) {
                q.append(" -from:(").append(String.join(" OR ", companyClauses)).append(")");
            }
            if (!people.isEmpty()) {
                q.append(" -from:(").append(peopleList).append(") -to:(").append(peopleList)
                        .append(") -cc:(").append(peopleList).append(")");
            }
            who = "everyone else (not your own company, not the people on this project's RFIs)";
        } else if (scope == Scope.DOMAIN) {
            List<String> clauses = company.clauses();
            if (clauses.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Your company's email domain could not be found. Ask the admin to set "
                                + "app.rfi.inbox.company-domains (for example yourcompany.com).");
            }
            if (clauses.size() > MAX_EXCLUDED_ADDRESSES) {
                clauses = clauses.subList(0, MAX_EXCLUDED_ADDRESSES);
            }
            q.append(" from:(").append(String.join(" OR ", clauses)).append(")");
            if (!people.isEmpty()) {
                // what "People on my RFIs" already shows is not repeated here
                q.append(" -from:(").append(peopleList).append(") -to:(").append(peopleList)
                        .append(") -cc:(").append(peopleList).append(")");
            }
            who = "people of your own company (not the people on the selected RFI)";
        } else {
            if (people.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "No emails to show yet - this RFI has no people on its From / To / CC list. Switch to \"Everyone else\" to see your other emails.");
            }
            q.append(" (from:(").append(peopleList).append(") OR to:(").append(peopleList)
                    .append(") OR cc:(").append(peopleList).append("))");
            who = "the people on the selected RFI (From / To / CC)";
        }
        return finish(q, text, searchBody, scope, who);
    }

    private QueryPlan finish(StringBuilder q, String text, boolean searchBody, Scope applied, String who) {
        String where = "";
        if (!text.isEmpty()) {
            if (searchBody) {
                // Gmail full-text search: subject, people AND the body of the mail (done inside Gmail, nothing downloaded)
                q.append(" (").append(text).append(")");
                where = " (subject, people and email body)";
            } else {
                // Default: only the subject and the people, so a word that merely appears in a long body is not a hit
                String t = text.replace('"', ' ').replace(':', ' ').replaceAll("\\s+", " ").trim();
                if (!t.isEmpty()) {
                    q.append(" (subject:(").append(t).append(") OR from:(").append(t).append(") OR to:(").append(t)
                            .append(") OR cc:(").append(t).append("))");
                }
                where = " (subject and people - turn on body search to look inside the emails)";
            }
        }
        boolean everyone = applied == Scope.ANYONE && !anyoneHidePromotions;
        String description = "Showing mail from " + who
                + (text.isEmpty() ? "" : " matching \"" + text + "\"" + where)
                + (everyone
                        ? ". Mail already linked to or named after an existing RFI, and mail you removed, is hidden."
                        : ". Promotions, social, newsletters, auto-replies, mail already linked to an RFI and mail you removed are hidden.");
        return new QueryPlan(q.toString(), applied, description);
    }

    // ── Small helpers ────────────────────────────────────────────────────

    private static Scope parseScope(String raw) {
        if (raw == null || raw.isBlank()) {
            return Scope.PARTICIPANTS;
        }
        try {
            return Scope.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unknown scope. Allowed values: PARTICIPANTS, DOMAIN, ANYONE");
        }
    }

    /** Free-text search typed by the user: bounded, and no brackets that could break out of our query. */
    private static String cleanSearch(String raw) {
        if (raw == null) {
            return "";
        }
        String t = raw.replaceAll("[(){}]", " ").replaceAll("\\s+", " ").trim();
        return t.length() > 100 ? t.substring(0, 100).trim() : t;
    }

    /** To + CC addresses of the RFI that are safe to place in a Gmail query. */
    private Set<String> safeParticipants(Rfi rfi) {
        Set<String> out = new LinkedHashSet<>();
        for (String email : rfiAccessService.participantEmails(rfi)) {
            if (email != null && SAFE_ADDRESS.matcher(email).matches()) {
                out.add(email.toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    /** Who is "our own company": domains (work mail) + exact addresses (free-mail users such as gmail.com). */
    private static final class Company {
        static final Company EMPTY = new Company(Set.of(), Set.of());
        final Set<String> domains;
        final Set<String> addresses;

        Company(Set<String> domains, Set<String> addresses) {
            this.domains = domains;
            this.addresses = addresses;
        }

        boolean contains(String email) {
            if (email == null) {
                return false;
            }
            if (addresses.contains(email)) {
                return true;
            }
            String d = domainOf(email);
            if (d == null) {
                return false;
            }
            for (String c : domains) {
                if (d.equals(c) || d.endsWith("." + c)) {
                    return true;
                }
            }
            return false;
        }

        /** Gmail "from:" / "-from:" terms: "@domain" for a company, the exact address otherwise. */
        List<String> clauses() {
            List<String> out = new ArrayList<>();
            for (String d : domains) {
                out.add("@" + d);
            }
            for (String a : addresses) {
                if (SAFE_ADDRESS.matcher(a).matches()) {
                    out.add(a);
                }
            }
            return out;
        }
    }

    /**
     * Our own company: the caller's Gmail, every employee account email, every address an RFI was ever sent
     * from, and anything listed in app.rfi.inbox.company-domains. Three small queries, nothing stored.
     */
    private Company companyOf(Mailbox box) {
        String key = box.email == null ? "" : box.email.toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        synchronized (companyCache) {
            CachedCompany hit = companyCache.get(key);
            if (hit != null && now - hit.at() < COMPANY_TTL_MS) {
                return hit.company(); // ~10 small database reads saved on every click
            }
        }
        Company fresh = computeCompany(box);
        synchronized (companyCache) {
            companyCache.put(key, new CachedCompany(fresh, now));
        }
        return fresh;
    }

    /**
     * "Our own company" changes rarely, but working it out costs about ten small database reads - and it was done
     * on every click of "Same company" / "Everyone else". Kept for 10 minutes, for at most 8 mailboxes (a few KB).
     */
    private static final long COMPANY_TTL_MS = 10 * 60_000L;

    private record CachedCompany(Company company, long at) {
    }

    private final Map<String, CachedCompany> companyCache = new java.util.LinkedHashMap<>(8, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedCompany> eldest) {
            return size() > 8;
        }
    };

    private Company computeCompany(Mailbox box) {
        Set<String> domains = new LinkedHashSet<>();
        Set<String> addresses = new LinkedHashSet<>();
        addCompany(domains, addresses, box.email);
        try {
            for (UserRepository.EmployeeRow row : userRepository.findAllEmployeeRows()) {
                addCompany(domains, addresses, row.getEmail());
            }
        } catch (Exception e) {
            log.warn("Inbox: could not read employee emails: {}", e.getMessage());
        }
        try {
            for (String sender : rfiRepository.findDistinctSenderEmails()) {
                addCompany(domains, addresses, sender);
            }
        } catch (Exception e) {
            log.warn("Inbox: could not read RFI sender emails: {}", e.getMessage());
        }
        // Every other place the app knows an employee's address: profile, old addresses, RFI Settings,
        // and the To / CC of internal RFIs (those go to employees).
        collectCompany(domains, addresses, "profile emails", companyEmailRepository::findProfileEmails);
        collectCompany(domains, addresses, "old addresses", companyEmailRepository::findAliasEmails);
        collectCompany(domains, addresses, "Gmail settings", companyEmailRepository::findGmailSettingsEmails);
        collectCompany(domains, addresses, "from settings", companyEmailRepository::findFromSettingsEmails);
        collectCompany(domains, addresses, "internal To lists", companyEmailRepository::findInternalToLists);
        collectCompany(domains, addresses, "internal CC lists", companyEmailRepository::findInternalCcLists);
        if (extraCompanyDomains != null) {
            for (String d : extraCompanyDomains.split("[,;\\s]+")) {
                String dom = d == null ? "" : d.trim().toLowerCase(Locale.ROOT);
                if (dom.matches("[a-z0-9.\\-]+\\.[a-z]{2,}") && !PUBLIC_DOMAINS.contains(dom)) {
                    domains.add(dom);
                }
            }
        }
        return new Company(domains, addresses);
    }

    /** Reads one list of addresses (a failure only skips that list) and adds every address found in it. */
    private void collectCompany(Set<String> domains, Set<String> addresses, String what,
                                java.util.function.Supplier<List<String>> source) {
        try {
            for (String raw : source.get()) {
                for (String email : RfiAccessService.parseEmails(raw)) {
                    addCompany(domains, addresses, email);
                }
            }
        } catch (Exception e) {
            log.warn("Inbox: could not read company {}: {}", what, e.getMessage());
        }
    }

    private static void addCompany(Set<String> domains, Set<String> addresses, String rawEmail) {
        String email = RfiAccessService.normalizeEmail(rawEmail);
        if (email == null) {
            return;
        }
        String d = domainOf(email);
        if (d == null) {
            return;
        }
        if (PUBLIC_DOMAINS.contains(d)) {
            addresses.add(email); // free mail: only this exact person is "our company"
        } else {
            domains.add(d);
        }
    }

    private static String domainOf(String email) {
        String e = RfiAccessService.normalizeEmail(email);
        return e == null ? null : e.substring(e.indexOf('@') + 1);
    }

    // ── "Already associated with an RFI" by subject / RFI number ─────────

    private static final Pattern REPLY_PREFIX = Pattern.compile("(?i)^\\s*((re|fw|fwd)\\s*:\\s*)+");
    private static final Pattern RFI_TOKEN = Pattern.compile("(?i)i?RFI\\s*#\\s*(\\d+)");

    private static String squash(String v) {
        return v == null ? "" : v.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /**
     * Message ids (of this page) whose subject says they belong to an existing RFI of ANY project:
     * the subject is an RFI's generated email subject, or it carries "RFI#nnn" / "iRFI#nnn" together with
     * the name of a project that really has that RFI. Two tiny queries for the whole page.
     */
    private Set<String> associatedBySubject(List<GmailEmailService.InboxMessageMeta> candidates) {
        Set<String> out = new HashSet<>();
        if (candidates.isEmpty()) {
            return out;
        }
        Map<String, String> subjectOf = new HashMap<>();
        Set<String> subjects = new LinkedHashSet<>();
        Set<String> digits = new LinkedHashSet<>();
        for (GmailEmailService.InboxMessageMeta m : candidates) {
            String subj = m.subject() == null ? "" : REPLY_PREFIX.matcher(m.subject()).replaceFirst("").trim();
            if (subj.isEmpty()) {
                continue;
            }
            subjectOf.put(m.messageId(), subj);
            subjects.add(subj);
            java.util.regex.Matcher x = RFI_TOKEN.matcher(subj);
            while (x.find()) {
                digits.add(x.group(1));
            }
        }
        if (subjects.isEmpty()) {
            return out;
        }
        Set<String> existing = new HashSet<>();
        try {
            for (String s : rfiRepository.findExistingEmailSubjects(subjects)) {
                existing.add(s.trim().toLowerCase(Locale.ROOT));
            }
        } catch (Exception e) {
            log.warn("Inbox: subject check failed: {}", e.getMessage());
        }
        List<String> projects = new ArrayList<>();
        if (!digits.isEmpty()) {
            try {
                for (RfiRepository.NumberProjectRow row : rfiRepository.findProjectsByNumberDigits(digits)) {
                    if (row.getProjectName() != null) {
                        projects.add(squash(row.getProjectName().replaceFirst("^\\s*\\d+\\s*\\.\\s*", "")));
                        projects.add(squash(row.getProjectName()));
                    }
                }
            } catch (Exception e) {
                log.warn("Inbox: RFI number check failed: {}", e.getMessage());
            }
        }
        for (Map.Entry<String, String> e : subjectOf.entrySet()) {
            String subj = e.getValue();
            if (existing.contains(subj.toLowerCase(Locale.ROOT))) {
                out.add(e.getKey());
                continue;
            }
            if (!projects.isEmpty() && RFI_TOKEN.matcher(subj).find()) {
                String flat = squash(subj);
                for (String pr : projects) {
                    if (pr.length() >= 3 && flat.contains(pr)) {
                        out.add(e.getKey());
                        break;
                    }
                }
            }
        }
        return out;
    }

    private static boolean isNoReply(String email) {
        if (email == null) {
            return false;
        }
        String local = email.substring(0, email.indexOf('@') > 0 ? email.indexOf('@') : email.length());
        return NO_REPLY_LOCAL_PART.matcher(local).find();
    }

    /** "Jane Doe <jane@x.com>" -> "Jane Doe"; falls back to the address. */
    private static String displayName(String from, String email) {
        if (from != null) {
            int lt = from.indexOf('<');
            if (lt > 0) {
                String name = from.substring(0, lt).replace("\"", "").trim();
                if (!name.isEmpty()) {
                    return name;
                }
            }
        }
        return email != null ? email : (from != null ? from : "Unknown sender");
    }

    private void markInvalidIfExpired(Mailbox box, Exception e) {
        if (RfiErrors.isInvalidGrant(e)) {
            try {
                rfiSettingsService.markTokenAsInvalid(box.userId);
            } catch (Exception ignored) {
                // best effort, same as a failed manual sync
            }
        }
    }
}