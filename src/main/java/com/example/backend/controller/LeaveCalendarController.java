package com.example.backend.controller;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.backend.entity.DateType;
import com.example.backend.entity.LeaveRequest;
import com.example.backend.entity.LeaveType;
import com.example.backend.entity.Status;
import com.example.backend.repository.LeaveRequestRepository;
import com.example.backend.service.HolidayCalendar;

/**
 * Team leave calendar: GET /leaves/calendar?month=yyyy-MM
 *
 * Restricted to ONE person: the account with role OWNER and the username in
 * app.leave-calendar.username (default "noor"). Everyone else gets 403.
 * Read-only, uses the existing leave table. Leave reasons are not returned.
 */
@RestController
@RequestMapping("/leaves")
public class LeaveCalendarController {

    private final LeaveRequestRepository repo;
    private final String calendarUsername;

    public LeaveCalendarController(LeaveRequestRepository repo,
                                   @Value("${app.leave-calendar.username:noor}") String calendarUsername) {
        this.repo = repo;
        this.calendarUsername = calendarUsername.trim();
    }

    @GetMapping("/calendar")
    public ResponseEntity<?> getCalendar(@RequestParam String month) {
        if (!isCalendarOwner()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied");
        }

        YearMonth ym;
        try {
            ym = YearMonth.parse(month);
        } catch (DateTimeParseException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Month must be in yyyy-MM format.");
        }
        LocalDate start = ym.atDay(1);
        LocalDate end = ym.atEndOfMonth();

        List<Map<String, Object>> entries = new ArrayList<>();
        for (LeaveRequest l : repo.findForCalendar(start, end)) {
            boolean change = l.getStatus() == Status.REAPPROVAL_PENDING;

            // The leave as it stands today. A leave with a change request is still approved.
            addEntry(entries, l, l.getFromDate(), l.getToDate(), l.getDateType(), l.getHalfSession(),
                    l.getHours(), l.getLeaveType(), change ? "APPROVED" : l.getStatus().name(), start, end);

            // The proposed new dates, still waiting for a decision.
            if (change) {
                addEntry(entries, l, l.getPendingFromDate(), l.getPendingToDate(),
                        l.getPendingDateType() != null ? l.getPendingDateType() : l.getDateType(),
                        l.getPendingHalfSession(), l.getPendingHours(),
                        l.getPendingLeaveType() != null ? l.getPendingLeaveType() : l.getLeaveType(),
                        "CHANGE_REQUESTED", start, end);
            }
        }

        List<Map<String, Object>> holidays = HolidayCalendar.all().stream()
                .filter(h -> !h.date().isBefore(start) && !h.date().isAfter(end))
                .map(h -> Map.<String, Object>of("date", h.date(), "name", h.name()))
                .toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("entries", entries);
        body.put("holidays", holidays);
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(body);
    }

    private void addEntry(List<Map<String, Object>> out, LeaveRequest l,
                          LocalDate from, LocalDate to, DateType dateType, String halfSession,
                          Double hours, LeaveType leaveType, String state,
                          LocalDate start, LocalDate end) {
        if (from == null) return;
        LocalDate last = to != null ? to : from;
        if (from.isAfter(end) || last.isBefore(start)) return;

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.getId());
        m.put("employeeName", l.getEmployeeName());
        m.put("leaveType", leaveType != null ? leaveType.name() : null);
        m.put("dateType", dateType != null ? dateType.name() : null);
        m.put("halfSession", halfSession);
        m.put("hours", hours);
        m.put("fromDate", from);
        m.put("toDate", last);
        m.put("state", state);
        out.add(m);
    }

    private boolean isCalendarOwner() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null
                && calendarUsername.equalsIgnoreCase(auth.getName())
                && auth.getAuthorities().stream().anyMatch(a -> "ROLE_OWNER".equals(a.getAuthority()));
    }
}
