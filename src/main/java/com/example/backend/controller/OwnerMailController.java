package com.example.backend.controller;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.backend.entity.ApiResponse;
import com.example.backend.service.OwnerMailService;
import com.example.backend.service.OwnerMailService.DeleteResult;
import com.example.backend.service.OwnerMailService.DraftView;
import com.example.backend.service.OwnerMailService.HistoryDetail;
import com.example.backend.service.OwnerMailService.HistoryPage;
import com.example.backend.service.OwnerMailService.InboxMail;
import com.example.backend.service.OwnerMailService.InboxPage;
import com.example.backend.service.OwnerMailService.RecipientView;
import com.example.backend.service.OwnerMailService.SendRequest;
import com.example.backend.service.OwnerMailService.SendResult;

/**
 * OwnerMailController.java  (NEW FILE)
 * ---------------------------------------------------------------------
 * Header "Send Mail" button — OWNER ONLY (class-level @PreAuthorize; the
 * app already has @EnableMethodSecurity). Always scoped to the logged-in
 * owner, never to an id sent by the browser.
 *
 *   GET    /owner-mail/recipients
 *   POST   /owner-mail/ai-draft            {instruction, tone, audience}
 *   POST   /owner-mail/send                {subject, body, to:{groups,userIds}, cc:{groups,userIds}, oneEmail, aiPrompt}
 *   GET    /owner-mail/history?page=0&size=20
 *   GET    /owner-mail/history/{id}
 *   DELETE /owner-mail/history/{id}?gmail=false
 *   POST   /owner-mail/history/delete      {ids, gmail}
 *   POST   /owner-mail/history/purge       {days, gmail}
 *   GET    /owner-mail/inbox?q=&pageToken=&size=15   latest Gmail mails, or a Gmail search (Forward tab)
 *   GET    /owner-mail/inbox/{messageId}             one mail in full, to forward it
 * ---------------------------------------------------------------------
 */
@RestController
@RequestMapping("/owner-mail")
@PreAuthorize("hasRole('OWNER')")
public class OwnerMailController {

    private final OwnerMailService service;

    public OwnerMailController(OwnerMailService service) {
        this.service = service;
    }

    private String me() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }

    public record DraftRequest(String instruction, String tone, String audience) {}

    public record DeleteRequest(List<Long> ids, Boolean gmail) {}

    public record PurgeRequest(Integer days, Boolean gmail) {}

    @GetMapping("/recipients")
    public ResponseEntity<ApiResponse<List<RecipientView>>> recipients() {
        return ResponseEntity.ok(ApiResponse.success(service.recipients()));
    }

    @PostMapping("/ai-draft")
    public ResponseEntity<ApiResponse<DraftView>> aiDraft(@RequestBody DraftRequest body) {
        return ResponseEntity.ok(ApiResponse.success(
                service.aiDraft(me(), body.instruction(), body.tone(), body.audience())));
    }

    @PostMapping("/send")
    public ResponseEntity<ApiResponse<SendResult>> send(@RequestBody SendRequest body) {
        SendResult r = service.send(me(), body);
        String msg = r.failed() == 0
                ? "Sent to " + r.sent() + (r.sent() == 1 ? " person" : " people")
                : "Sent to " + r.sent() + ", failed for " + r.failed();
        return ResponseEntity.ok(ApiResponse.success(msg, r));
    }

    @GetMapping("/history")
    public ResponseEntity<ApiResponse<HistoryPage>> history(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(ApiResponse.success(service.history(me(), page, size)));
    }

    @GetMapping("/history/{id}")
    public ResponseEntity<ApiResponse<HistoryDetail>> detail(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.success(service.detail(me(), id)));
    }

    @DeleteMapping("/history/{id}")
    public ResponseEntity<ApiResponse<DeleteResult>> deleteOne(
            @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean gmail) {
        return ResponseEntity.ok(ApiResponse.success(service.delete(me(), List.of(id), gmail)));
    }

    @PostMapping("/history/delete")
    public ResponseEntity<ApiResponse<DeleteResult>> deleteMany(@RequestBody DeleteRequest body) {
        return ResponseEntity.ok(ApiResponse.success(
                service.delete(me(), body.ids(), Boolean.TRUE.equals(body.gmail()))));
    }

    @PostMapping("/history/purge")
    public ResponseEntity<ApiResponse<DeleteResult>> purge(@RequestBody PurgeRequest body) {
        int days = body.days() == null ? 30 : body.days();
        return ResponseEntity.ok(ApiResponse.success(service.purge(me(), days, Boolean.TRUE.equals(body.gmail()))));
    }

    /** Forward tab: latest inbox mails, or Gmail search results when q is given. */
    @GetMapping("/inbox")
    public ResponseEntity<ApiResponse<InboxPage>> inbox(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String pageToken,
            @RequestParam(defaultValue = "15") int size) {
        return ResponseEntity.ok(ApiResponse.success(service.inbox(me(), q, pageToken, size)));
    }

    /** Forward tab: one mail in full (subject + body) so it can be loaded into the composer. */
    @GetMapping("/inbox/{messageId}")
    public ResponseEntity<ApiResponse<InboxMail>> inboxMail(@PathVariable String messageId) {
        return ResponseEntity.ok(ApiResponse.success(service.readInbox(me(), messageId)));
    }
}