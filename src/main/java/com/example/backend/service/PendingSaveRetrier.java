package com.example.backend.service;

import java.time.Instant;
import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * Safety net for "the email went out but saving the RFI failed" (R6).
 *
 * When the immediate retries in RfiServiceImpl#persistAfterSend all fail, the save is parked here and
 * retried every 30 seconds for about an hour. The email is NEVER sent again - only the database save
 * is repeated - so the client can never get a duplicate.
 *
 * It lives in memory: if the server restarts while something is parked, the job is lost; the log line
 * "EMAIL SENT BUT NOT SAVED" still carries the Gmail message id so it can be restored by hand.
 */
@Component
@Slf4j
public class PendingSaveRetrier {

    private static final int MAX_ATTEMPTS = 120;   // 120 x 30 s = about 1 hour

    private static final class Job {
        final String what;
        final String gmailMessageId;
        final String gmailThreadId;
        final Runnable save;
        final Runnable afterSaved;
        int attempts = 0;
        final Instant queuedAt = Instant.now();

        Job(String what, String gmailMessageId, String gmailThreadId, Runnable save, Runnable afterSaved) {
            this.what = what;
            this.gmailMessageId = gmailMessageId;
            this.gmailThreadId = gmailThreadId;
            this.save = save;
            this.afterSaved = afterSaved;
        }
    }

    private final ConcurrentLinkedQueue<Job> queue = new ConcurrentLinkedQueue<>();

    /**
     * @param save       does the database save (must be safe to call again: it runs in its own transaction)
     * @param afterSaved optional; runs once after a successful save (e.g. releases a parked RFI number)
     */
    public void enqueue(String what, String gmailMessageId, String gmailThreadId, Runnable save, Runnable afterSaved) {
        queue.add(new Job(what, gmailMessageId, gmailThreadId, save, afterSaved));
        log.warn("Parked the save of {} (gmailMessageId={}) - it will be retried in the background; the email is NOT resent.",
                what, gmailMessageId);
    }

    public int pendingCount() {
        return queue.size();
    }

    @Scheduled(fixedDelay = 30_000L, initialDelay = 30_000L)
    public void retryParked() {
        if (queue.isEmpty()) {
            return;
        }
        Iterator<Job> it = queue.iterator();
        while (it.hasNext()) {
            Job job = it.next();
            job.attempts++;
            try {
                job.save.run();
                log.info("Parked save of {} succeeded on background attempt {}", job.what, job.attempts);
                finish(it, job);
            } catch (DataIntegrityViolationException dup) {
                // The record (or its unique message id / number) already exists: it was saved after all.
                log.warn("Parked save of {} hit an existing row - treating it as already saved: {}", job.what, dup.getMessage());
                finish(it, job);
            } catch (RuntimeException e) {
                if (job.attempts >= MAX_ATTEMPTS) {
                    log.error("EMAIL SENT BUT NOT SAVED (gave up after {} background attempts): {} gmailMessageId={} "
                            + "gmailThreadId={} queuedAt={} - restore this record manually, do NOT resend.",
                            job.attempts, job.what, job.gmailMessageId, job.gmailThreadId, job.queuedAt, e);
                    it.remove();
                } else {
                    log.warn("Parked save of {} still failing (attempt {}): {}", job.what, job.attempts, e.toString());
                }
            }
        }
    }

    private void finish(Iterator<Job> it, Job job) {
        it.remove();
        if (job.afterSaved != null) {
            try {
                job.afterSaved.run();
            } catch (RuntimeException e) {
                log.warn("After-save step for {} failed: {}", job.what, e.toString());
            }
        }
    }
}