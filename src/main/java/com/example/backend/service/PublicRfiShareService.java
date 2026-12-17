package com.example.backend.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.dto.PublicRfiShareDto;
import com.example.backend.entity.ProjectStatus;
import com.example.backend.entity.RfiInternalStage;
import com.example.backend.entity.RfiStatus;
import com.example.backend.entity.RfiShareLink;
import com.example.backend.entity.ShareLink;
import com.example.backend.entity.ShareScope;
import com.example.backend.entity.RfiTeamType;
import com.example.backend.repository.ProjectStatusRepository;
import com.example.backend.repository.RfiShareHistoryReadRepository;
import com.example.backend.repository.RfiShareLinkRepository;
import com.example.backend.repository.RfiShareReadRepository;
import com.example.backend.repository.ShareLinkRepository;

/**
 * Builds the read-only snapshot behind GET /public/share/rfi/{token} AND behind
 * GET /public/share/{token}/rfis, with an in-memory cache so the Railway database
 * and the Render instance stay quiet.
 *
 * TWO KINDS OF TOKEN, ONE CACHE
 *  - an RFI link token (rfi_share_links)  -> {@link #get(String)}
 *  - a PROJECT link token (share_links), the one behind the client portal's
 *    /client=TOKEN address -> {@link #getForProjectLink(String)}. The same token that shows the
 *    project overview then also shows the RFIs of every project that link covers (CLIENT scope:
 *    all the client's projects, limited to the link's year; PROJECT scope: that project).
 *    Revoking or expiring the project link therefore stops the RFI view too, and RFIs of
 *    those projects appear on their own as they are sent.
 *    Project-link entries are cached under the key "P:" + token (a real token never has a colon).
 * (Same idea as {@link PublicShareService}, plus push-style invalidation.)
 *
 * COST MODEL - what actually touches the database
 * ------------------------------------------------
 *  - Nothing runs in the background. No scheduler, no websocket, no SSE, no
 *    Gmail polling. If nobody has a link open, this class costs exactly zero.
 *  - A link that IS open costs at most ONE reload (3 small column-limited
 *    queries) per FRESH_SECONDS, no matter how many people have it open
 *    (concurrent requests share a single load).
 *  - "Live" comes from INVALIDATION, not from short polling: whenever an RFI is
 *    created, changes status (reply / resubmit / reopen / email import / manual)
 *    or changes priority, the app calls {@link #evictProjectAfterCommit}. The
 *    cached copy for that project is then marked stale, so the very next poll
 *    reloads it. That is why FRESH_SECONDS can be long (3 minutes) while a change
 *    still reaches the client within one poll. The long TTL is only a safety net
 *    for changes that bypass the hooks (e.g. a project rename).
 *  - The browser polls with If-None-Match. When nothing changed the reply is an
 *    empty 304 served from memory: no DB, almost no bandwidth.
 *  - "last viewed" is written at most once per TOUCH_INTERVAL_SECONDS per link
 *    using a tiny UPDATE (no entity load).
 *  - Unknown / revoked / expired tokens are remembered for a minute, so scanners
 *    and stale tabs can't hammer the DB.
 *  - Load shedding: a token we have never loaded can only cost a DB lookup
 *    COLD_LOADS_PER_MINUTE times a minute in total. Past that we answer 429
 *    without touching the DB, so a flood of random tokens cannot spike Railway.
 *  - If the DB is briefly unreachable, the last good snapshot is served (up to
 *    STALE_OK_MINUTES) instead of an error.
 *
 * MEMORY: at most MAX_ENTRIES snapshots, each capped at MAX_RFIS RFIs with at
 * most MAX_HISTORY_PER_RFI history rows each (a few tens of KB).
 *
 * Assumes ONE backend instance (Render). With several instances each keeps its
 * own cache and an invalidation only reaches the instance that handled it
 * (others catch up within FRESH_SECONDS).
 *
 * Deliberately NOT @Transactional: a cache hit must not open a DB transaction.
 * Only the actual load runs in a short read-only transaction (TransactionTemplate).
 *
 * Tunable without a code change (optional env / properties):
 *   app.rfishare.fresh-seconds        default 180
 *   app.rfishare.max-rfis             default 200
 *   app.rfishare.cold-loads-per-min   default 40
 */
@Service
public class PublicRfiShareService {

    private static final Logger log = LoggerFactory.getLogger(PublicRfiShareService.class);

    // ── Fixed tuning ──────────────────────────────────────────────────────
    private static final long MISS_SECONDS = 60;
    private static final long TOUCH_INTERVAL_SECONDS = 300;
    private static final long STALE_OK_MINUTES = 10;
    private static final long RETRY_AFTER_FAILURE_SECONDS = 10;
    private static final long COLD_WINDOW_SECONDS = 60;

    private static final int MAX_ENTRIES = 200;
    private static final int MAX_MISSES = 2000;
    private static final int MAX_HISTORY_PER_RFI = 40;
    private static final int MAX_HISTORY_ROWS = 3000;
    private static final int LOCK_STRIPES = 32;

    /** Real tokens are 32 URL-safe chars; reject junk without touching the DB. */
    /** Cache-key prefix for a PROJECT share link's RFI view (see class comment). */
    private static final String PROJECT_LINK_PREFIX = "P:";

    private static final Pattern TOKEN_FORMAT = Pattern.compile("[A-Za-z0-9_-]{16,64}");

    private static final long MISS_NANOS = TimeUnit.SECONDS.toNanos(MISS_SECONDS);
    private static final long STALE_OK_NANOS = TimeUnit.MINUTES.toNanos(STALE_OK_MINUTES);
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(RETRY_AFTER_FAILURE_SECONDS);
    private static final long COLD_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(COLD_WINDOW_SECONDS);

    // ── Public result type ────────────────────────────────────────────────
    /** A snapshot plus its ETag (a fingerprint of the data, not of the time). */
    public record Snapshot(PublicRfiShareDto dto, String etag) {
    }

    // ── Cache internals ───────────────────────────────────────────────────
    /** `projectLink` = true when `id` is a share_links id (project link), false for an rfi_share_links id. */
    private record LinkInfo(Long id, Instant expiresAt, boolean projectLink) {
    }

    private static final class Entry {
        final LinkInfo link;
        final Snapshot snapshot;
        /** Lower-cased names of every project this snapshot shows RFIs of (for invalidation). */
        final Set<String> projectKeys;
        final long loadedNanos;
        volatile long freshUntil;
        volatile Instant lastTouch;

        Entry(LinkInfo link, Snapshot snapshot, Set<String> projectKeys, long loadedNanos,
              long freshNanos, Instant lastTouch) {
            this.link = link;
            this.snapshot = snapshot;
            this.projectKeys = projectKeys;
            this.loadedNanos = loadedNanos;
            this.freshUntil = loadedNanos + freshNanos;
            this.lastTouch = lastTouch;
        }
    }

    private static final class Miss {
        final HttpStatus status;
        final String message;
        final long expiresNanos;

        Miss(HttpStatus status, String message, long expiresNanos) {
            this.status = status;
            this.message = message;
            this.expiresNanos = expiresNanos;
        }
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Miss> misses = new ConcurrentHashMap<>();
    private final Object[] locks = new Object[LOCK_STRIPES];

    // Fixed-window counter for loads of tokens we hold no cached copy of.
    private final AtomicLong coldWindowStart = new AtomicLong(System.nanoTime());
    private final AtomicInteger coldWindowCount = new AtomicInteger();

    private final long freshNanos;
    private final int maxRfis;
    private final int coldLoadsPerMinute;

    private final RfiShareLinkRepository linkRepository;
    private final ShareLinkRepository shareLinkRepository;
    private final ProjectStatusRepository projectStatusRepository;
    private final RfiShareReadRepository rfiReadRepository;
    private final RfiShareHistoryReadRepository historyReadRepository;
    private final TransactionTemplate readTx;

    public PublicRfiShareService(
            RfiShareLinkRepository linkRepository,
            ShareLinkRepository shareLinkRepository,
            ProjectStatusRepository projectStatusRepository,
            RfiShareReadRepository rfiReadRepository,
            RfiShareHistoryReadRepository historyReadRepository,
            PlatformTransactionManager transactionManager,
            @Value("${app.rfishare.fresh-seconds:180}") long freshSeconds,
            @Value("${app.rfishare.max-rfis:200}") int maxRfis,
            @Value("${app.rfishare.cold-loads-per-min:40}") int coldLoadsPerMinute) {
        this.linkRepository = linkRepository;
        this.shareLinkRepository = shareLinkRepository;
        this.projectStatusRepository = projectStatusRepository;
        this.rfiReadRepository = rfiReadRepository;
        this.historyReadRepository = historyReadRepository;
        this.freshNanos = TimeUnit.SECONDS.toNanos(Math.max(10, freshSeconds));
        this.maxRfis = Math.max(1, Math.min(maxRfis, 500));
        this.coldLoadsPerMinute = Math.max(5, coldLoadsPerMinute);
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new Object();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // Public API
    // ═════════════════════════════════════════════════════════════════════

    /**
     * Returns the current snapshot for an RFI link token.
     * Throws ResponseStatusException 404 (unknown token / RFI or project gone),
     * 410 (revoked / expired) or 429 (too many first-time lookups right now).
     */
    public Snapshot get(String token) {
        return fetch(token, token);
    }

    /**
     * Returns the RFIs a PROJECT share link (the client portal's /client=TOKEN link) covers.
     * Same errors as {@link #get(String)}; the "token" here is the project link's token.
     */
    public Snapshot getForProjectLink(String token) {
        if (token == null || !TOKEN_FORMAT.matcher(token).matches()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This link is not valid.");
        }
        return fetch(PROJECT_LINK_PREFIX + token, token);
    }

    /** `key` is the cache key (the token itself, or "P:" + token); `token` is the raw token from the URL. */
    private Snapshot fetch(String key, String token) {
        if (token == null || !TOKEN_FORMAT.matcher(token).matches()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This link is not valid.");
        }

        long now = System.nanoTime();

        Miss miss = misses.get(key);
        if (miss != null) {
            if (miss.expiresNanos - now > 0) {
                throw new ResponseStatusException(miss.status, miss.message);
            }
            misses.remove(key, miss);
        }

        Entry hit = entries.get(key);
        if (hit != null && hit.freshUntil - now > 0) {
            return serve(key, hit);
        }

        // Cache miss / stale: only ONE thread per key goes to the DB.
        synchronized (lockFor(key)) {
            Entry current = entries.get(key);
            if (current != null && current.freshUntil - System.nanoTime() > 0) {
                return serve(key, current);
            }
            return serve(key, reload(key, current));
        }
    }

    /** Forget a token's cached snapshot (used when a link is revoked). */
    public void evict(String token) {
        if (token != null) {
            entries.remove(token);
            entries.remove(PROJECT_LINK_PREFIX + token);
        }
    }

    /**
     * A PROJECT share link was revoked: forget its RFI view too, once the revoke has committed.
     * (Called by ShareLinkService.revoke.)
     */
    public void evictProjectLinkAfterCommit(String token) {
        if (token != null) {
            runAfterCommit(() -> entries.remove(PROJECT_LINK_PREFIX + token));
        }
    }

    /**
     * Evict once the surrounding transaction (e.g. the revoke) has committed,
     * so a concurrent reload can't put the still-active copy back.
     */
    public void evictAfterCommit(String token) {
        runAfterCommit(() -> evict(token));
    }

    /**
     * Marks every cached snapshot that shows this project's RFIs as stale, so the
     * next poll reloads it. The old copy is kept (not removed) so it can still be
     * served if the database happens to be unreachable at that moment.
     *
     * Cheap and safe to call from anywhere: it only touches memory, never throws.
     */
    public void invalidateProject(String projectName) {
        try {
            String key = keyOf(projectName);
            if (key.isEmpty() || entries.isEmpty()) {
                return;
            }
            long expired = System.nanoTime() - 1;
            for (Entry e : entries.values()) {
                if (e.projectKeys.contains(key)) {
                    e.freshUntil = expired;
                }
            }
        } catch (RuntimeException ex) {
            log.warn("RFI share invalidation failed (ignored): {}", ex.toString());
        }
    }

    /**
     * Invalidate once the surrounding transaction has committed - so the reload
     * triggered by the next poll sees the NEW data, not the old. Runs right away
     * when there is no transaction. This is the method the RFI services call.
     */
    public void evictProjectAfterCommit(String projectName) {
        runAfterCommit(() -> invalidateProject(projectName));
    }

    private static void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // Serving from cache
    // ═════════════════════════════════════════════════════════════════════

    private Snapshot serve(String token, Entry e) {
        Instant expiresAt = e.link.expiresAt();
        if (expiresAt != null && Instant.now().isAfter(expiresAt)) {
            entries.remove(token, e);
            rememberMiss(token, HttpStatus.GONE, "This link has expired.");
            throw new ResponseStatusException(HttpStatus.GONE, "This link has expired.");
        }
        touchLastViewed(e);
        return e.snapshot;
    }

    private void touchLastViewed(Entry e) {
        Instant now = Instant.now();
        synchronized (e) {
            Instant last = e.lastTouch;
            if (last != null && Duration.between(last, now).getSeconds() < TOUCH_INTERVAL_SECONDS) {
                return;
            }
            e.lastTouch = now;
        }
        try {
            if (e.link.projectLink()) {
                shareLinkRepository.touchLastViewed(e.link.id(), now);
            } else {
                linkRepository.touchLastViewed(e.link.id(), now);
            }
        } catch (RuntimeException ex) {
            // Never fail a client's page just because the "last viewed" note couldn't be saved.
            log.warn("Could not update last_viewed_at for RFI share link {}: {}", e.link.id(), ex.toString());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // Loading from the database
    // ═════════════════════════════════════════════════════════════════════

    private Entry reload(String token, Entry previous) {   // `token` is the cache key here
        // A token we hold nothing for is the only way to cause "new" DB work from
        // outside, so it is the one thing we rate-limit (see class comment).
        if (previous == null && !allowColdLoad()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Too many requests right now. Please try again in a minute.");
        }
        try {
            Instant carriedTouch = previous == null ? null : previous.lastTouch;
            Entry fresh = readTx.execute(status -> token.startsWith(PROJECT_LINK_PREFIX)
                    ? loadForProjectLink(token.substring(PROJECT_LINK_PREFIX.length()), carriedTouch)
                    : load(token, carriedTouch));
            entries.put(token, fresh);
            trimIfNeeded();
            return fresh;
        } catch (ResponseStatusException e) {
            entries.remove(token);
            HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
            if (status == HttpStatus.NOT_FOUND || status == HttpStatus.GONE) {
                rememberMiss(token, status, e.getReason());
            }
            throw e;
        } catch (RuntimeException e) {
            // Database hiccup (e.g. Railway waking up): keep showing the last good data.
            if (previous != null && System.nanoTime() - previous.loadedNanos < STALE_OK_NANOS) {
                log.warn("RFI share reload failed, serving previous copy: {}", e.toString());
                previous.freshUntil = System.nanoTime() + RETRY_NANOS;
                return previous;
            }
            throw e;
        }
    }

    private boolean allowColdLoad() {
        long now = System.nanoTime();
        long start = coldWindowStart.get();
        if (now - start > COLD_WINDOW_NANOS && coldWindowStart.compareAndSet(start, now)) {
            coldWindowCount.set(0);
        }
        return coldWindowCount.incrementAndGet() <= coldLoadsPerMinute;
    }

    /** Runs inside a short read-only transaction: 1 link query + 1 RFI query + 1 history query. */
    private Entry load(String token, Instant carriedTouch) {
        RfiShareLink link = linkRepository.findByToken(token)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "This link is not valid."));

        if (!link.isActive()) {
            throw new ResponseStatusException(HttpStatus.GONE, "This link has been revoked.");
        }
        if (link.getExpiresAt() != null && Instant.now().isAfter(link.getExpiresAt())) {
            throw new ResponseStatusException(HttpStatus.GONE, "This link has expired.");
        }

        List<RfiShareReadRepository.RfiRow> rows;
        String projectName;
        String client;
        boolean truncated = false;
        boolean projectScope = RfiShareLink.SCOPE_PROJECT.equals(link.getScope());

        if (projectScope) {
            ProjectStatus project = projectStatusRepository.findById(link.getProjectId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "This project is no longer available."));
            projectName = project.getProjectName();
            client = project.getClient();

            // One extra row tells us whether the list was cut off.
            rows = new ArrayList<>(rfiReadRepository.findByProject(
                    projectName, RfiTeamType.EXTERNAL, PageRequest.of(0, maxRfis + 1)));
            // The query already excludes internal records; this keeps the rule in ONE place (isClientVisible).
            rows.removeIf(r -> !isClientVisible(r));
            if (rows.size() > maxRfis) {
                truncated = true;
                rows = new ArrayList<>(rows.subList(0, maxRfis));
            }
        } else {
            RfiShareReadRepository.RfiRow row = rfiReadRepository.findRowById(link.getRfiId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "This RFI is no longer available."));
            // Re-checked on every load: if an RFI is (or goes back to) INTERNAL, is still a draft or is
            // still inside the Checker / Owner workflow, the link stops showing it.
            if (!isClientVisible(row)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This RFI is no longer available.");
            }
            projectName = row.getProjectName();
            client = link.getClient();
            rows = List.of(row);
        }

        String title = projectScope ? projectName : (rows.isEmpty() ? projectName : rows.get(0).getRfiNumber());

        return assemble(link.getId(), link.getExpiresAt(), false, link.getScope(), title, client, projectName,
                Set.of(keyOf(projectName)), rows, truncated, carriedTouch);
    }

    /**
     * The RFI view of a PROJECT share link (the client portal's /client=TOKEN link): every client-visible
     * RFI of the project (PROJECT scope) or of all the client's projects in the link's year (CLIENT scope).
     * Runs inside a short read-only transaction: 1 link query + 1 project query + 1 RFI query + 1 history query.
     */
    private Entry loadForProjectLink(String token, Instant carriedTouch) {
        ShareLink link = shareLinkRepository.findByToken(token)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "This link is not valid."));

        if (!link.isActive()) {
            throw new ResponseStatusException(HttpStatus.GONE, "This link has been revoked.");
        }
        if (link.getExpiresAt() != null && Instant.now().isAfter(link.getExpiresAt())) {
            throw new ResponseStatusException(HttpStatus.GONE, "This link has expired.");
        }

        boolean projectScope = link.getScope() == ShareScope.PROJECT;
        List<ProjectStatus> projects;
        if (projectScope) {
            ProjectStatus p = projectStatusRepository.findById(link.getProjectId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "This project is no longer available."));
            projects = List.of(p);
        } else {
            String client = link.getClient();
            String year = link.getShareYear();
            // The DB comparison may be case-insensitive; the project page matches the client exactly, so do the same.
            projects = projectStatusRepository.findByClient(client).stream()
                    .filter(p -> client != null && client.equals(p.getClient()))
                    .filter(p -> year == null || year.equals(p.getYear()))
                    .toList();
        }

        Set<String> names = new LinkedHashSet<>();
        Set<String> keys = new LinkedHashSet<>();
        for (ProjectStatus p : projects) {
            String n = p.getProjectName();
            if (n != null && !n.isBlank()) {
                names.add(n);
                keys.add(keyOf(n));
            }
        }

        boolean truncated = false;
        List<RfiShareReadRepository.RfiRow> rows = new ArrayList<>();
        if (!names.isEmpty()) {
            // One extra row tells us whether the list was cut off.
            rows.addAll(rfiReadRepository.findByProjects(names, RfiTeamType.EXTERNAL, PageRequest.of(0, maxRfis + 1)));
            rows.removeIf(r -> !isClientVisible(r));
            if (rows.size() > maxRfis) {
                truncated = true;
                rows = new ArrayList<>(rows.subList(0, maxRfis));
            }
        }

        String projectName = projectScope && !projects.isEmpty() ? projects.get(0).getProjectName() : null;
        String title = projectScope ? projectName : link.getClient();

        return assemble(link.getId(), link.getExpiresAt(), true, link.getScope().name(), title, link.getClient(),
                projectName, keys, rows, truncated, carriedTouch);
    }

    /** Turns the RFI rows into the public (whitelisted) snapshot + cache entry. Shared by both kinds of link. */
    private Entry assemble(Long linkId, Instant linkExpiresAt, boolean projectLink, String scope, String title, String client,
                           String projectName, Set<String> projectKeys,
                           List<RfiShareReadRepository.RfiRow> rows, boolean truncated, Instant carriedTouch) {
        History loaded = loadHistory(rows);
        Map<Long, List<PublicRfiShareDto.Event>> historyByRfi = loaded.events();

        Instant lastChange = null;
        List<PublicRfiShareDto.Rfi> out = new ArrayList<>(rows.size());
        for (RfiShareReadRepository.RfiRow r : rows) {
            // A client sees the RFI from the moment it was sent to them: the internal phase
            // (creation date, checker feedback, internal statuses) is never shown.
            Instant created = loaded.clientStart().get(r.getId());
            if (created == null) {
                created = toInstant(r.getCreatedAt());
            }
            Instant responded = toInstant(r.getResponseReceivedAt());
            List<PublicRfiShareDto.Event> history = historyByRfi.getOrDefault(r.getId(), List.of());

            Instant activity = latest(created, responded);
            if (!history.isEmpty()) {
                activity = latest(activity, history.get(history.size() - 1).at());
            }
            lastChange = latest(lastChange, activity);

            out.add(new PublicRfiShareDto.Rfi(
                    r.getId(),
                    r.getRfiNumber(),
                    r.getProjectName(),
                    r.getSubject(),
                    r.getDiscipline() == null ? null : r.getDiscipline().name(),
                    r.getPriority() == null ? null : r.getPriority().name(),
                    r.getStatus() == null ? null : r.getStatus().name(),
                    created,
                    responded,
                    activity,
                    history));
        }

        PublicRfiShareDto dto = new PublicRfiShareDto(
                scope,
                title,
                client,
                projectName,
                Instant.now(),
                lastChange,
                truncated,
                out);

        long now = System.nanoTime();
        return new Entry(
                new LinkInfo(linkId, linkExpiresAt, projectLink),
                new Snapshot(dto, etagOf(dto)),
                projectKeys,
                now,
                freshNanos,
                carriedTouch);
    }

    /** What the client may see of the history, plus the moment each RFI "started" for the client. */
    private record History(Map<Long, List<PublicRfiShareDto.Event>> events, Map<Long, Instant> clientStart) {
    }

    /**
     * One query for every listed RFI's status changes, grouped + trimmed in memory.
     *
     * The client only ever sees what happened AFTER the RFI was sent to them:
     *  - an iRFI converted in place: everything before transitionedAt is internal;
     *  - an older generated draft: everything before the draft was dispatched (the row that leaves DRAFTING)
     *    is internal;
     *  - a plain external RFI: everything.
     * On top of that, no internal-only status (DRAFTING / INTERNAL_APPROVED) is ever sent to the browser:
     * such an event is dropped, and such an "old status" is blanked.
     */
    private History loadHistory(List<RfiShareReadRepository.RfiRow> rows) {
        Map<Long, List<PublicRfiShareDto.Event>> grouped = new HashMap<>();
        Map<Long, Instant> clientStart = new HashMap<>();
        if (rows.isEmpty()) {
            return new History(grouped, clientStart);
        }
        List<Long> ids = rows.stream().map(RfiShareReadRepository.RfiRow::getId).toList();
        List<RfiShareHistoryReadRepository.HistoryRow> history =
                historyReadRepository.findForRfis(ids, PageRequest.of(0, MAX_HISTORY_ROWS));

        // 1) When did each RFI become visible to the client?
        //    - converted iRFI: transitionedAt
        //    - older generated draft: the (earliest) history row that LEAVES "Drafting" for a live status
        Map<Long, LocalDateTime> visibleFrom = new HashMap<>();
        for (RfiShareReadRepository.RfiRow r : rows) {
            if (r.getTransitionedAt() != null) {
                visibleFrom.put(r.getId(), r.getTransitionedAt());
            }
        }
        Map<Long, LocalDateTime> dispatchedAt = new HashMap<>();
        for (RfiShareHistoryReadRepository.HistoryRow h : history) {
            if (h.getOldStatus() == RfiStatus.DRAFTING
                    && h.getNewStatus() != null
                    && h.getNewStatus() != RfiStatus.DRAFTING
                    && h.getNewStatus() != RfiStatus.CANCELLED
                    && h.getChangedAt() != null) {
                dispatchedAt.merge(h.getRfiId(), h.getChangedAt(),
                        (x, y) -> x.isBefore(y) ? x : y);   // keep the earliest
            }
        }
        dispatchedAt.forEach(visibleFrom::putIfAbsent);   // transitionedAt (if any) wins
        for (RfiShareReadRepository.RfiRow r : rows) {
            LocalDateTime from = visibleFrom.get(r.getId());
            clientStart.put(r.getId(), toInstant(from != null ? from : r.getCreatedAt()));
        }

        // 2) Keep only client-visible rows. Rows arrive newest-first: keep the newest
        //    MAX_HISTORY_PER_RFI per RFI, then flip to oldest-first.
        for (RfiShareHistoryReadRepository.HistoryRow h : history) {
            LocalDateTime from = visibleFrom.get(h.getRfiId());
            if (from != null && h.getChangedAt() != null && h.getChangedAt().isBefore(from)) {
                continue;   // internal phase: never shown to the client
            }
            if (isInternalOnlyStatus(h.getNewStatus())) {
                continue;   // e.g. a "Drafting" event: the client never had that RFI yet
            }
            RfiStatus oldStatus = h.getOldStatus();
            if (isInternalOnlyStatus(oldStatus)) {
                oldStatus = null;   // the first client-facing row must not reveal where it came from
            }
            List<PublicRfiShareDto.Event> list = grouped.computeIfAbsent(h.getRfiId(), k -> new ArrayList<>());
            if (list.size() < MAX_HISTORY_PER_RFI) {
                list.add(new PublicRfiShareDto.Event(
                        oldStatus == null ? null : oldStatus.name(),
                        h.getNewStatus() == null ? null : h.getNewStatus().name(),
                        toInstant(h.getChangedAt())));
            }
        }
        grouped.values().forEach(Collections::reverse);
        return new History(grouped, clientStart);
    }

    // ═════════════════════════════════════════════════════════════════════
    // Small helpers
    // ═════════════════════════════════════════════════════════════════════

    /** Statuses that only exist inside the team: the client must never see them. */
    private static boolean isInternalOnlyStatus(RfiStatus status) {
        return status == RfiStatus.DRAFTING || status == RfiStatus.INTERNAL_APPROVED;
    }

    /**
     * THE rule for what a client may see (used by the project list, the single-RFI link and link creation).
     * An RFI is client-visible only when ALL of these are true:
     *  - it is an EXTERNAL RFI (never an internal "iRFI");
     *  - it is not a draft / internal-approved record (nothing has been sent to the client yet);
     *  - it is not still inside the Drafter -> Checker -> Owner workflow (stage empty, or DISPATCHED).
     */
    public static boolean isClientVisible(RfiShareReadRepository.RfiRow row) {
        if (row == null) {
            return false;
        }
        if (row.getTeamType() != RfiTeamType.EXTERNAL) {
            return false;
        }
        if (isInternalOnlyStatus(row.getStatus())) {
            return false;
        }
        RfiInternalStage stage = row.getInternalStage();
        return stage == null || stage == RfiInternalStage.DISPATCHED;
    }

    private Object lockFor(String token) {
        return locks[(token.hashCode() & 0x7fffffff) % LOCK_STRIPES];
    }

    private void rememberMiss(String token, HttpStatus status, String message) {
        if (misses.size() >= MAX_MISSES) {
            long now = System.nanoTime();
            misses.values().removeIf(m -> m.expiresNanos - now <= 0);
            if (misses.size() >= MAX_MISSES) {
                misses.clear();
            }
        }
        misses.put(token, new Miss(status, message == null ? "This link is not valid." : message,
                System.nanoTime() + MISS_NANOS));
    }

    private void trimIfNeeded() {
        if (entries.size() > MAX_ENTRIES) {
            long now = System.nanoTime();
            entries.values().removeIf(e -> now - e.loadedNanos > STALE_OK_NANOS);
        }
    }

    /**
     * Fingerprint of what the client would SEE. Excludes generatedAt (which
     * changes on every reload) so an unchanged page keeps the same ETag.
     */
    private static String etagOf(PublicRfiShareDto dto) {
        String basis = dto.scope() + "|" + dto.title() + "|" + dto.client() + "|" + dto.projectName() + "|"
                + dto.lastChange() + "|" + dto.truncated() + "|" + dto.rfis();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(basis.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                hex.append(String.format("%02x", hash[i]));
            }
            return "\"" + hex + "\"";
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is always present; fall back to something that still changes with the data.
            return "\"" + Integer.toHexString(basis.hashCode()) + "\"";
        }
    }

    /** Rfi / history store timestamps as LocalDateTime.now() in the server zone. */
    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static Instant latest(Instant a, Instant b) {
        if (a == null) return b;
        if (b == null) return a;
        return b.isAfter(a) ? b : a;
    }

    private static String keyOf(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }
}