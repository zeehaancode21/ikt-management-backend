package com.example.backend.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.backend.dto.RfiProjectSummaryDto;
import com.example.backend.entity.RfiPriority;
import com.example.backend.entity.RfiStatus;
import com.example.backend.repository.RfiRepository;

/**
 * Per-project RFI counts for the RFI Dashboard "Projects" section.
 *
 * Replaces downloading every RFI (with email bodies) just to count them: one narrow query,
 * counted here. The status groups MUST match the dashboard (RfiDashboard.tsx / RfiProjectsSection.tsx):
 *   waiting = sent, no answer yet          replied = an answer came back, to be reviewed
 *   closed  = finished                     other   = drafts, cancelled and anything else (internal RFIs are counted by their status too)
 */
@Service
public class RfiSummaryService {

    private static final Set<RfiStatus> WAITING = EnumSet.of(
            RfiStatus.SUBMITTED, RfiStatus.ISSUED, RfiStatus.SENT, RfiStatus.OPEN,
            RfiStatus.AWAITING_RESPONSE, RfiStatus.OUTSTANDING, RfiStatus.RESUBMITTED, RfiStatus.REOPENED);
    private static final Set<RfiStatus> REPLIED = EnumSet.of(
            RfiStatus.RESPONSE_RECEIVED, RfiStatus.UNDER_REVIEW, RfiStatus.PARTIALLY_ANSWERED);

    @Autowired
    private RfiRepository rfiRepository;

    @Transactional(readOnly = true)
    public List<RfiProjectSummaryDto> getProjectSummaries() {
        Map<String, RfiProjectSummaryDto> byProject = new LinkedHashMap<>();

        // PERFORMANCE / MEMORY: the database groups the RFIs (project + status + priority + team type) and
        // returns a COUNT per group, so a few dozen small rows come back instead of one row per RFI.
        // The rules below are exactly the ones that were applied to each single RFI before - each group
        // simply adds its whole count at once.
        for (RfiRepository.SummaryGroupRow row : rfiRepository.findSummaryGroups()) {
            RfiProjectSummaryDto dto = byProject.computeIfAbsent(row.getProjectName(), name -> {
                RfiProjectSummaryDto d = new RfiProjectSummaryDto();
                d.setProjectName(name);
                return d;
            });
            final int n = row.getCnt() == null ? 0 : row.getCnt().intValue();
            dto.setTotal(dto.getTotal() + n);

            // An INTERNAL RFI is waiting on the team (Drafter -> Checker -> Owner), so it is counted by its status
            // exactly like an external one: "waiting", "urgent" and "oldest waiting" included. This now matches the
            // numbers the frontend calculates itself (project popup, Excel export, dashboard).
            // Statuses that are not waiting for anyone (e.g. DRAFTING / INTERNAL_APPROVED = a draft with the Owner)
            // still fall under "other" through the status rules below.

            RfiStatus status = row.getStatus();
            if (status != null && WAITING.contains(status)) {
                dto.setWaiting(dto.getWaiting() + n);
                RfiPriority p = row.getPriority();
                if (p == RfiPriority.HIGH || p == RfiPriority.URGENT) {
                    dto.setUrgent(dto.getUrgent() + n);
                }
                LocalDateTime oldest = row.getOldestAt();
                if (oldest != null && (dto.getOldestWaitingAt() == null || oldest.isBefore(dto.getOldestWaitingAt()))) {
                    dto.setOldestWaitingAt(oldest);
                }
            } else if (status != null && REPLIED.contains(status)) {
                dto.setReplied(dto.getReplied() + n);
            } else if (status == RfiStatus.CLOSED) {
                dto.setClosed(dto.getClosed() + n);
            } else {
                dto.setOther(dto.getOther() + n);
            }
        }

        List<RfiProjectSummaryDto> out = new ArrayList<>(byProject.values());
        out.sort(Comparator.comparing(RfiProjectSummaryDto::getProjectName, String.CASE_INSENSITIVE_ORDER));
        return out;
    }
}