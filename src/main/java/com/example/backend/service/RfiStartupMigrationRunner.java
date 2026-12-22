package com.example.backend.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.example.backend.repository.RfiRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * Runs once at startup (every start, but it is idempotent and costs one tiny query each):
 *
 *  1. Re-encrypts old Gmail secrets/tokens (hardcoded AES/ECB key) with AES-256-GCM.
 *  2. Trims whitespace from rfis.sent_by, so the reply poll can use the index
 *     (it used to need TRIM(sent_by) = ?, which cannot use an index).
 *  3. Turns the RFI status columns from a MySQL ENUM(...) into VARCHAR(32), but only if they
 *     still are an ENUM. Hibernate (ddl-auto=update) creates them as ENUM and never adds new
 *     values to it, so saving OPEN / INTERNAL_APPROVED / DRAFTING would fail with
 *     "Data truncated for column 'status'". As VARCHAR, every future status just works.
 *     The permission type columns get the same treatment, so new permission types save too.
 *
 * Failures are logged and never stop the application from starting.
 * Switch off with  rfi.migrations.on-startup=false
 */
@Component
@Slf4j
public class RfiStartupMigrationRunner implements ApplicationRunner {

    @Autowired
    private RfiSettingsService rfiSettingsService;

    @Autowired
    private RfiRepository rfiRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Value("${rfi.migrations.on-startup:true}")
    private boolean enabled = true;

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            return;
        }
        try {
            rfiSettingsService.reencryptLegacySecrets();
        } catch (Exception e) {
            log.error("RFI secret re-encryption failed: {}", e.getClass().getSimpleName());
        }
        try {
            int trimmed = rfiRepository.trimSentBy();
            if (trimmed > 0) {
                log.info("Trimmed whitespace from sent_by on {} RFI row(s)", trimmed);
            }
        } catch (Exception e) {
            log.warn("sent_by trim skipped: {}", e.getClass().getSimpleName());
        }
        try {
            backfillNumberDigits();
        } catch (Exception e) {
            log.warn("RFI number-digits backfill skipped: {}", e.toString());
        }
        try {
            widenNotificationContent();
        } catch (Exception e) {
            log.warn("notifications.content widening skipped: {}", e.toString());
        }
        try {
            widenEmailAddressColumns();
        } catch (Exception e) {
            log.warn("rfi_email_messages address widening skipped: {}", e.toString());
        }
        try {
            widenStatusColumns();
        } catch (Exception e) {
            log.error("ENUM column migration failed - new statuses/permission types cannot be saved until it is applied: {}",
                    e.toString());
        }
    }

    /**
     * Fills rfis.rfi_number_digits for RFIs created before that column existed ("iRFI#005" -> "005"), so the
     * database rule "iRFI#005 and RFI#005 can never both exist" covers them too. Cancelled numbers
     * ("iRFI#005-C") stay NULL on purpose. A row that would break the rule is logged and skipped.
     */
    private void backfillNumberDigits() {
        var rows = jdbcTemplate.queryForList(
                "SELECT id, rfi_number FROM rfis WHERE rfi_number_digits IS NULL");
        if (rows.isEmpty()) {
            return;
        }
        java.util.regex.Pattern digits = java.util.regex.Pattern.compile("#(\\d{1,9})");
        int done = 0;
        for (var row : rows) {
            String number = String.valueOf(row.get("rfi_number"));
            if (number.matches(".*-C\\d*$")) {
                continue;
            }
            java.util.regex.Matcher m = digits.matcher(number);
            if (!m.find()) {
                continue;
            }
            try {
                jdbcTemplate.update("UPDATE rfis SET rfi_number_digits = ? WHERE id = ?", m.group(1), row.get("id"));
                done++;
            } catch (Exception e) {
                log.warn("RFI id {} ({}) clashes with another RFI number of the same project - fix it by hand: {}",
                        row.get("id"), number, e.getClass().getSimpleName());
            }
        }
        if (done > 0) {
            log.info("Filled rfi_number_digits on {} RFI row(s)", done);
        }
    }

    /**
     * notifications.content must be TEXT. A table created by an older version has it as VARCHAR(255) and
     * Hibernate (ddl-auto=update) never widens an existing column, so a longer RFI notification failed with
     * "Data too long for column 'content'". Widened once; nothing happens when it already is a TEXT type.
     */
    private void widenNotificationContent() {
        var columns = jdbcTemplate.queryForList(
                "SELECT DATA_TYPE AS ty FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'notifications' AND COLUMN_NAME = 'content'");
        if (columns.isEmpty()) {
            return;   // fresh schema: Hibernate creates it as TEXT
        }
        String type = String.valueOf(columns.get(0).get("ty")).toLowerCase();
        if (type.equals("text") || type.equals("mediumtext") || type.equals("longtext")) {
            return;
        }
        jdbcTemplate.execute("ALTER TABLE `notifications` MODIFY COLUMN `content` TEXT NOT NULL");
        log.info("Changed notifications.content from {} to TEXT so long RFI notifications can be saved", type);
    }

    /**
     * rfi_email_messages.from_address / to_address / cc_address must be TEXT. A table created by an older version has
     * them as VARCHAR(255) and Hibernate (ddl-auto=update) never widens an existing column, so an email with many
     * recipients failed with "Data too long for column 'to_address'" and could not be linked to its RFI.
     * Widened once per column; nothing happens when it already is a TEXT type.
     */
    private void widenEmailAddressColumns() {
        var columns = jdbcTemplate.queryForList(
                "SELECT COLUMN_NAME AS c, DATA_TYPE AS ty, IS_NULLABLE AS n FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'rfi_email_messages' "
                        + "AND COLUMN_NAME IN ('from_address', 'to_address', 'cc_address')");
        for (var col : columns) {
            String type = String.valueOf(col.get("ty")).toLowerCase();
            if (type.equals("text") || type.equals("mediumtext") || type.equals("longtext")) {
                continue;
            }
            String column = String.valueOf(col.get("c"));   // from the query above (fixed literals), never user input
            boolean nullable = "YES".equalsIgnoreCase(String.valueOf(col.get("n")));
            jdbcTemplate.execute("ALTER TABLE `rfi_email_messages` MODIFY COLUMN `" + column + "` TEXT"
                    + (nullable ? " NULL" : " NOT NULL"));
            log.info("Changed rfi_email_messages.{} from {} to TEXT so long recipient lists can be saved", column, type);
        }
    }

    /**
     * rfis.status, rfi_status_history.old_status / new_status and the two permission type columns:
     * ENUM -> VARCHAR(32), keeping NULL-ability.
     */
    private void widenStatusColumns() {
        var columns = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME AS t, COLUMN_NAME AS c, COLUMN_TYPE AS ty, IS_NULLABLE AS n "
                        + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND ("
                        + "(TABLE_NAME = 'rfis' AND COLUMN_NAME = 'status') OR "
                        + "(TABLE_NAME = 'rfi_status_history' AND COLUMN_NAME IN ('old_status', 'new_status')) OR "
                        + "(TABLE_NAME = 'permission_request' AND COLUMN_NAME IN ('permission_type', 'pending_permission_type')))");
        for (var col : columns) {
            String type = String.valueOf(col.get("ty")).toLowerCase();
            if (!type.startsWith("enum")) {
                continue;   // already VARCHAR (or a fresh schema): nothing to do
            }
            String table = String.valueOf(col.get("t"));
            String column = String.valueOf(col.get("c"));
            boolean nullable = "YES".equalsIgnoreCase(String.valueOf(col.get("n")));
            // Names come from the query above (fixed literals), never from user input.
            jdbcTemplate.execute("ALTER TABLE `" + table + "` MODIFY COLUMN `" + column + "` VARCHAR(32)"
                    + (nullable ? " NULL" : " NOT NULL"));
            log.info("Changed {}.{} from ENUM to VARCHAR(32) so new values can be saved",
                    table, column);
        }
    }
}