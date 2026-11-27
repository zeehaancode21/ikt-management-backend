package com.example.backend.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * "Parking" a new RFI number for the few seconds an RFI is being emailed.
 *
 * WHY: the RFI number is written into the email subject BEFORE the RFI row is saved. Before, the whole
 * project was LOCKED while Gmail was sending (up to 90 seconds), so a slow Gmail send blocked every other
 * RFI of that project, and the lock only worked on one server.
 *
 * NOW: the number is reserved here in a split second, the lock is released at once, and the (slow) email
 * is sent with NO lock held. Other people can create RFIs for the same project at the same time; they
 * simply get the next numbers.
 *
 * HOW IT STAYS SAFE
 *   - A small table (rfi_number_reservations) has a UNIQUE key on (project, number). If two servers try to
 *     take the same number, the database lets only one win and the other picks the next number. This is
 *     what makes numbering safe on more than one server.
 *   - A copy is also kept in memory, so numbering stays correct on one server even if the table could
 *     not be created (for example a database user without CREATE rights).
 *   - If the email fails, the number is handed back (no gap). If the server dies mid-send, the number just
 *     stays used: a gap in the numbering, never a duplicate.
 *
 * The table is created automatically at start-up. Nothing else needs to be set up.
 */
@Component
public class RfiNumberReservations {

    private static final Logger log = LoggerFactory.getLogger(RfiNumberReservations.class);

    /** Reservations older than this are cleaned up (they only exist when a server died mid-send). */
    private static final long STALE_MS = 7L * 24 * 60 * 60 * 1000;

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    /** In-memory copy: "projectkey|RFI#007". */
    private final Set<String> memory = ConcurrentHashMap.newKeySet();

    private volatile boolean dbReady = false;

    @PostConstruct
    void createTableIfMissing() {
        if (jdbcTemplate == null) {
            return;
        }
        try {
            jdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS rfi_number_reservations ("
                            + "project_key VARCHAR(255) NOT NULL, "
                            + "rfi_number VARCHAR(40) NOT NULL, "
                            + "reserved_at BIGINT NOT NULL, "
                            + "PRIMARY KEY (project_key, rfi_number))");
            dbReady = true;
        } catch (RuntimeException e) {
            log.warn("RFI number reservations: could not create the table, using memory only "
                    + "(fine on one server): {}", e.toString());
        }
    }

    private static String keyOf(String projectName) {
        String k = projectName == null ? "" : projectName.trim().toLowerCase(Locale.ROOT);
        return k.length() > 255 ? k.substring(0, 255) : k;
    }

    /**
     * Tries to take this number for the project.
     * @return true = it is yours; false = somebody already holds it (pick the next number)
     */
    public boolean tryReserve(String projectName, String rfiNumber) {
        final String project = keyOf(projectName);
        final String memKey = project + "|" + rfiNumber;
        if (!memory.add(memKey)) {
            return false;
        }
        if (dbReady) {
            try {
                long now = System.currentTimeMillis();
                jdbcTemplate.update("DELETE FROM rfi_number_reservations WHERE reserved_at < ?", now - STALE_MS);
                jdbcTemplate.update(
                        "INSERT INTO rfi_number_reservations (project_key, rfi_number, reserved_at) VALUES (?, ?, ?)",
                        project, rfiNumber, now);
            } catch (DuplicateKeyException taken) {
                memory.remove(memKey);
                return false;
            } catch (RuntimeException e) {
                // Database problem: keep going on the in-memory copy (single-server safety).
                log.warn("RFI number reservation could not be written to the database: {}", e.toString());
            }
        }
        return true;
    }

    /** Hands the number back (email failed / nothing was saved) or tidies up after the RFI row was saved. */
    public void release(String projectName, String rfiNumber) {
        final String project = keyOf(projectName);
        memory.remove(project + "|" + rfiNumber);
        if (dbReady) {
            try {
                jdbcTemplate.update(
                        "DELETE FROM rfi_number_reservations WHERE project_key = ? AND rfi_number = ?",
                        project, rfiNumber);
            } catch (RuntimeException e) {
                log.warn("RFI number reservation could not be released: {}", e.toString());
            }
        }
    }

    /** Every number currently parked for this project (this server + other servers). */
    public List<String> reservedNumbers(String projectName) {
        final String project = keyOf(projectName);
        List<String> result = new ArrayList<>();
        final String prefix = project + "|";
        for (String m : memory) {
            if (m.startsWith(prefix)) {
                result.add(m.substring(prefix.length()));
            }
        }
        if (dbReady) {
            try {
                for (String n : jdbcTemplate.queryForList(
                        "SELECT rfi_number FROM rfi_number_reservations WHERE project_key = ?",
                        String.class, project)) {
                    if (n != null && !result.contains(n)) {
                        result.add(n);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("RFI number reservations could not be read from the database: {}", e.toString());
            }
        }
        return result;
    }
}