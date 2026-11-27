package com.example.backend.controller;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.backend.dto.RfiBodySearchHitDto;
import com.example.backend.dto.RfiProjectSummaryDto;
import com.example.backend.entity.ApiResponse;
import com.example.backend.entity.Rfi;
import com.example.backend.entity.RfiDiscipline;
import com.example.backend.entity.RfiPriority;
import com.example.backend.entity.RfiTeamType;
import com.example.backend.service.RfiAccessService;
import com.example.backend.service.RfiBodySearchService;
import com.example.backend.service.RfiMyListService;
import com.example.backend.service.RfiService;
import com.example.backend.service.RfiSummaryService;

/**
 * RFIs of ALL projects in one call. Read-only. Guarded by the same RFI module gate as the
 * per-project RFI routes (see WebConfig: /api/rfis/**).
 *   GET /api/rfis/all   - every RFI (RFI portal dashboard, "All projects" option)
 *   GET /api/rfis/summary - RFI counts per project (RFI dashboard "Projects" section); no RFI bodies
 *   GET /api/rfis/search-body?q= - cross-project search inside the email bodies (Body switch)
 *   GET /api/rfis/mine  - only the RFIs the logged-in person is on the To or CC list of,
 *                         most recently updated first (Dashboard "My RFIs" section)
 */
@RestController
@RequestMapping("/api/rfis")
public class RfiAllController {

    @Autowired
    private RfiService rfiService;

    @Autowired
    private RfiAccessService rfiAccessService;

    @Autowired
    private RfiMyListService rfiMyListService;

    @Autowired
    private RfiSummaryService rfiSummaryService;

    @Autowired
    private RfiBodySearchService rfiBodySearchService;

    // GET /api/rfis/search-body?q=beam connection
    // "Search RFIs" with the Body switch on, across ALL projects: small rows (id, project, number, subject, status)
    // of the RFIs that have the text in the subject / body of any of their emails. Read-only, nothing stored.
    // Same module gate as /api/rfis/all, so it shows nothing the RFI module does not already show.
    @GetMapping("/search-body")
    public ResponseEntity<ApiResponse<List<RfiBodySearchHitDto>>> searchBodyAllProjects(@RequestParam("q") String q) {
        return ResponseEntity.ok(ApiResponse.success(rfiBodySearchService.searchAllProjects(q)));
    }

    // GET /api/rfis/summary
    // One small row per project: total / waiting / replied / closed / other / urgent + oldest waiting.
    // Same module gate as /api/rfis/all (see WebConfig), and the same visibility: whoever may open the
    // RFI module already sees every project's RFIs, so the counts reveal nothing new.
    @GetMapping("/summary")
    public ResponseEntity<ApiResponse<List<RfiProjectSummaryDto>>> getProjectSummary() {
        return ResponseEntity.ok(ApiResponse.success(rfiSummaryService.getProjectSummaries()));
    }

    // GET /api/rfis/all?teamType=INTERNAL&discipline=STRUCTURAL&priority=HIGH
    @GetMapping("/all")
    public ResponseEntity<ApiResponse<List<Rfi>>> getAllRfis(
            @RequestParam(required = false) RfiTeamType teamType,
            @RequestParam(required = false) RfiDiscipline discipline,
            @RequestParam(required = false) String priority) {
        List<Rfi> rfis = rfiService.getAllRfis(teamType, discipline, RfiPriority.parse(priority));
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        rfiAccessService.annotate(rfis, username);
        // PERFORMANCE: this is every RFI of every project. The dashboard never shows the email body (up to 20,000
        // characters each) and the RFI popup loads the full RFI itself, so it is left out of this response.
        // The RFIs are detached copies (no open session), so this never touches the database.
        for (Rfi rfi : rfis) {
            rfi.setEmailBody(null);
        }
        return ResponseEntity.ok(ApiResponse.success(rfis));
    }

    // GET /api/rfis/mine?limit=100
    // RFIs (all projects) where the logged-in person's account email is on the To or CC list.
    // Newest activity first. Each RFI carries lastUpdatedAt and viewerListRole ("TO" / "CC").
    @GetMapping("/mine")
    public ResponseEntity<ApiResponse<List<Rfi>>> getMyRfis(@RequestParam(required = false) Integer limit) {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        int cap = limit == null
                ? RfiMyListService.DEFAULT_LIMIT
                : Math.max(1, Math.min(limit, RfiMyListService.MAX_LIMIT));
        List<Rfi> mine = rfiMyListService.getMyRfis(username, cap);
        // PERFORMANCE: "My RFIs" never shows the email body (the popup loads the full RFI itself).
        for (Rfi rfi : mine) {
            rfi.setEmailBody(null);
        }
        return ResponseEntity.ok(ApiResponse.success(mine));
    }
}