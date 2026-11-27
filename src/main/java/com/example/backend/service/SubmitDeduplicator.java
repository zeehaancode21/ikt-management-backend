package com.example.backend.service;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import jakarta.annotation.PostConstruct;

/**
 * Makes "send" endpoints idempotent against double submits.
 *
 * Problem: a double click, or a client / proxy retry while Gmail is slow, hits the
 * endpoint twice with the exact same payload. Each request ran the whole flow, so the
 * same RFI / email went out twice.
 *
 * Fix: the FIRST request with a given fingerprint runs the action. Any identical request
 * that arrives while it is running (or within a few seconds after it finished) does NOT
 * send again - it waits for the first one and gets the very same result back, so the UI
 * still sees a normal success response. If the first attempt fails, the entry is dropped
 * so the user can retry normally.
 *
 * Several servers (FIX): the in-memory part above only sees ONE server. So the first request also
 * writes a small "claim" row into the shared database (table rfi_send_claims, created automatically).
 * An identical request that reaches ANOTHER server finds the claim and is refused with a clear message
 * instead of sending the email a second time. If the database claim cannot be used for any reason, it is
 * skipped and the in-memory protection still works exactly as before.
 */
@Component
public class SubmitDeduplicator {

    private static final Logger log = LoggerFactory.getLogger(SubmitDeduplicator.class);

    /**
     * How long a finished (successful) send keeps absorbing identical repeats. Was 30 s, which also
     * swallowed a genuine second identical action (e.g. the same short reply sent twice on purpose).
     * 10 s still covers double clicks and client retries; change it with app.rfi.dedupe-seconds.
     */
    @Value("${app.rfi.dedupe-seconds:10}")
    private long dedupeSeconds = 10;
    /** Safety net so a stuck in-flight entry can never block a user forever. */
    private static final long IN_FLIGHT_MAX_MS = TimeUnit.MINUTES.toMillis(3);

    private static final class Entry {
        final CompletableFuture<Object> future = new CompletableFuture<>();
        final long startedAt = System.currentTimeMillis();
        volatile long completedAt = 0L;
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    // ── Shared (database) claims, so a second SERVER cannot send the same thing twice ──
    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    private volatile boolean claimsReady = false;

    @PostConstruct
    void createClaimsTable() {
        if (jdbcTemplate == null) {
            return;
        }
        try {
            jdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS rfi_send_claims ("
                            + "claim_key VARCHAR(64) NOT NULL PRIMARY KEY, "
                            + "claimed_at BIGINT NOT NULL, "
                            + "completed_at BIGINT NULL)");
            claimsReady = true;
        } catch (RuntimeException e) {
            log.warn("Send claims: could not create the table, using memory only (fine on one server): {}", e.toString());
        }
    }

    /**
     * Takes the shared claim for this key. Throws 409 when another request (on any server) holds it:
     *  - still running (less than 3 minutes old), or
     *  - finished successfully within the last few seconds (a double click / retry).
     * Database trouble never blocks a send: it is logged and ignored.
     */
    public void claim(String key) {
        if (!claimsReady) {
            return;
        }
        long now = System.currentTimeMillis();
        try {
            jdbcTemplate.update("DELETE FROM rfi_send_claims WHERE claimed_at < ?", now - TimeUnit.DAYS.toMillis(1));
            jdbcTemplate.update("INSERT INTO rfi_send_claims (claim_key, claimed_at, completed_at) VALUES (?, ?, NULL)",
                    key, now);
        } catch (DuplicateKeyException exists) {
            try {
                java.util.List<java.util.Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT claimed_at, completed_at FROM rfi_send_claims WHERE claim_key = ?", key);
                if (!rows.isEmpty()) {
                    long claimedAt = ((Number) rows.get(0).get("claimed_at")).longValue();
                    Object done = rows.get(0).get("completed_at");
                    boolean running = done == null && now - claimedAt < IN_FLIGHT_MAX_MS;
                    boolean justFinished = done != null
                            && now - ((Number) done).longValue() < TimeUnit.SECONDS.toMillis(dedupeSeconds);
                    if (running || justFinished) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,
                                "The same request is already being processed (or was just sent). Please wait a moment and refresh.");
                    }
                    // Old / abandoned claim: take it over (only one request can win this update).
                    int took = jdbcTemplate.update(
                            "UPDATE rfi_send_claims SET claimed_at = ?, completed_at = NULL WHERE claim_key = ? AND claimed_at = ?",
                            now, key, claimedAt);
                    if (took == 0) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,
                                "The same request is already being processed. Please wait a moment and refresh.");
                    }
                }
            } catch (ResponseStatusException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("Send claim could not be checked (ignored): {}", e.toString());
            }
        } catch (RuntimeException e) {
            log.warn("Send claim could not be written (ignored): {}", e.toString());
        }
    }

    /** Marks the claim finished (kept for a few seconds so an immediate repeat is still refused). */
    private void completeClaim(String key) {
        if (!claimsReady) {
            return;
        }
        try {
            jdbcTemplate.update("UPDATE rfi_send_claims SET completed_at = ? WHERE claim_key = ?",
                    System.currentTimeMillis(), key);
        } catch (RuntimeException e) {
            log.warn("Send claim could not be completed (ignored): {}", e.toString());
        }
    }

    /** Drops the claim (the send failed or was refused, so a retry must be possible at once). */
    public void release(String key) {
        if (!claimsReady) {
            return;
        }
        try {
            jdbcTemplate.update("DELETE FROM rfi_send_claims WHERE claim_key = ?", key);
        } catch (RuntimeException e) {
            log.warn("Send claim could not be released (ignored): {}", e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    public <T> T runOnce(String key, Callable<T> action) throws Exception {
        purgeExpired();

        Entry mine = new Entry();
        Entry existing = entries.putIfAbsent(key, mine);

        if (existing != null) {
            log.warn("Duplicate submit ignored (same payload already sent/in progress): key={}", key.substring(0, Math.min(12, key.length())));
            try {
                return (T) existing.future.get(IN_FLIGHT_MAX_MS, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception ex) {
                    throw ex;
                }
                throw e;
            } catch (TimeoutException e) {
                throw new IllegalStateException("The original request is still being processed", e);
            }
        }

        boolean claimed = false;
        try {
            claim(key);          // shared with other servers (throws 409 if another server is on it)
            claimed = true;
            T result = action.call();
            mine.completedAt = System.currentTimeMillis();
            completeClaim(key);
            mine.future.complete(result);
            return result;
        } catch (Exception e) {
            // Failed -> let the user retry; waiting duplicates get the same error.
            entries.remove(key, mine);
            if (claimed) {
                release(key);
            }
            mine.future.completeExceptionally(e);
            throw e;
        }
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            boolean doneAndOld = e.completedAt > 0 && now - e.completedAt > TimeUnit.SECONDS.toMillis(dedupeSeconds);
            boolean stuck = e.completedAt == 0 && now - e.startedAt > IN_FLIGHT_MAX_MS;
            if (doneAndOld || stuck) {
                it.remove();
            }
        }
    }

    // ── Fingerprint helpers ─────────────────────────────────────────────

    /**
     * Builds a stable key from the request parts (null-safe).
     *
     * The key is a SHA-256 hash, not the raw text: the parts contain the email body and file
     * fingerprints, and the key is both kept in memory and written to the log on a duplicate
     * submit. Hashing keeps that content out of the log and keeps the map keys small.
     */
    public static String key(Object... parts) {
        StringBuilder sb = new StringBuilder();
        for (Object p : parts) {
            sb.append(p == null ? "<null>" : p.toString()).append('\u0001');
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** SHA-256 of a file's bytes (name + size included) so identical re-sends match. */
    public static String fileFingerprint(MultipartFile f) {
        if (f == null || f.isEmpty()) {
            return "nofile";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            // Stream in 8 KB chunks: f.getBytes() copied the whole file (up to 50 MB) into the heap just to hash it.
            try (java.io.InputStream in = f.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            String hash = HexFormat.of().formatHex(md.digest());
            return f.getOriginalFilename() + ":" + f.getSize() + ":" + hash;
        } catch (Exception e) {
            return f.getOriginalFilename() + ":" + f.getSize();
        }
    }

    public static String filesFingerprint(java.util.List<MultipartFile> files) {
        if (files == null || files.isEmpty()) {
            return "nofiles";
        }
        StringBuilder sb = new StringBuilder();
        for (MultipartFile f : files) {
            sb.append(fileFingerprint(f)).append(',');
        }
        return sb.toString();
    }
}