package com.example.backend.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.backend.entity.ApiResponse;
import com.example.backend.security.RfiModuleAccessInterceptor;
import com.example.backend.service.RfiReplyAutoCheckService;
import com.example.backend.service.RfiReplyAutoCheckService.CheckResult;

/**
 * POST /api/rfi-replies/check
 * Quietly looks for new email replies on the CALLER's own sent RFIs and, if any, imports
 * them (status change + notifications happen exactly as in the manual Sync Gmail).
 * Always scoped to the logged-in user (JWT); no id is taken from the client. Cheap and
 * throttled — see RfiReplyAutoCheckService. Falls under anyRequest().authenticated().
 *
 * Response data: { waiting, imported }. waiting = RFIs being watched (-1 = throttled,
 * nothing was checked); the app uses it to slow down when there is nothing to watch.
 */
@RestController
@RequestMapping("/api/rfi-replies")
public class RfiReplyCheckController {

    private final RfiReplyAutoCheckService service;
    private final RfiModuleAccessInterceptor moduleAccess;

    public RfiReplyCheckController(RfiReplyAutoCheckService service, RfiModuleAccessInterceptor moduleAccess) {
        this.service = service;
        this.moduleAccess = moduleAccess;
    }

    @PostMapping("/check")
    public ResponseEntity<ApiResponse<CheckResult>> check(
            @RequestParam(value = "force", defaultValue = "false") boolean force) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        // View-only people may not change RFIs, and importing a reply changes status - so nothing is checked for them.
        if (moduleAccess.isViewOnly(auth)) {
            return ResponseEntity.ok(ApiResponse.success(new CheckResult(0, 0)));
        }
        String username = auth.getName();
        // force=true is the user pressing Refresh: skip the 30 s throttle so it really checks.
        return ResponseEntity.ok(ApiResponse.success(service.checkUser(username, force)));
    }
}