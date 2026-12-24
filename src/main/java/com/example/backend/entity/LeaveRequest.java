package com.example.backend.entity;

import java.time.LocalDate;
import java.time.LocalDateTime;

import org.hibernate.annotations.CreationTimestamp;

import com.example.backend.config.UtcLocalDateTimeSerializer;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Table(indexes = {
        // per-employee history / month report / short-leave quota lookups
        @Index(name = "idx_leave_employee_from", columnList = "employeeName, fromDate"),
        // owner's pending queue
        @Index(name = "idx_leave_status", columnList = "status"),
        // "who is on leave today" and yearly summary range scans
        @Index(name = "idx_leave_from_to", columnList = "fromDate, toDate")
})
@Data
@NoArgsConstructor
@AllArgsConstructor
public class LeaveRequest {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private LocalDate fromDate;
    private LocalDate toDate;
    @Column(length = 1000)
    private String rejectionReason;

    // Owner's note when a CHANGE (reapproval) request was rejected.
    // The request itself stays APPROVED.
    @Column(length = 1000)
    private String changeRejectionReason;
    @Enumerated(EnumType.STRING)
    private DateType dateType;

    // Only relevant when dateType == HALF_DAY. e.g. "FIRST_HALF" / "SECOND_HALF".
    private String halfSession;

    // Only relevant when dateType == SHORT_LEAVE. Number of hours requested
    // for that single day (e.g. 1.0, 1.5, 2.0). Capped at 2 hrs/day and
    // 4 hrs/month — enforced in LeaveController.
    private Double hours;

    private String employeeName;

    @Column(length = 1000)
    private String reason;

    @Enumerated(EnumType.STRING)
    private Status status=Status.PENDING;



    @Enumerated(EnumType.STRING)
    private LeaveType leaveType;

    private double days;

    private int leaveTaken;

    // When the request was submitted. Set by the server (stored in UTC) and
    // sent with a trailing "Z" so each browser shows it in its own timezone.
    @CreationTimestamp
    @Column(updatable = false)
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonSerialize(using = UtcLocalDateTimeSerializer.class)
    private LocalDateTime createdDate;

    // When the latest change (reapproval) request was submitted.
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonSerialize(using = UtcLocalDateTimeSerializer.class)
    private LocalDateTime changeRequestedDate;

    // ── Reapproval (change-request) fields ──────────────────────────────
    // Populated only while status == REAPPROVAL_PENDING. They hold the
    // employee's *proposed* changes to an already-approved leave. The
    // original fromDate/toDate/etc above are left untouched until an
    // OWNER/ADMIN/MANAGER approves the change, at which point these values
    // are copied over the real fields and cleared again.
    private LocalDate pendingFromDate;
    private LocalDate pendingToDate;

    @Enumerated(EnumType.STRING)
    private DateType pendingDateType;

    private String pendingHalfSession;

    // Mirrors `hours` for a proposed change to a SHORT_LEAVE request.
    private Double pendingHours;

    @Enumerated(EnumType.STRING)
    private LeaveType pendingLeaveType;

    @Column(length = 1000)
    private String pendingReason;

    private Double pendingDays;

    // ── Auto-generated "Half-Day Permission" / "Full-Day Permission" leave ─
    // When an employee's cumulative APPROVED Permission-portal hours for a
    // calendar month reach 4h (Half-Day Permission, days=0.5) or 9h
    // (Full-Day Permission, days=1.0), the system automatically opens (and
    // keeps in sync) ONE leave record per employee per month here — see
    // com.example.backend.service.PermissionSurplusService. Only APPROVED
    // permission requests count toward this total. These three fields are
    // never set by the client.

    // True only for these system-generated records, so the UI can label
    // them distinctly ("Half-Day Permission" / "Full-Day Permission")
    // instead of showing them as an ordinary employee-submitted leave.
    private Boolean surplusPermission = false;

    // "yyyy-MM" of the month this surplus leave represents. Doubles as the
    // upsert key so we update/replace the one record for that employee +
    // month instead of creating duplicates as more permission hours come in.
    private String surplusMonth;

    // Total APPROVED permission hours logged for `surplusMonth` at the time
    // this record was last (re)computed — shown to the employee/owner so
    // it's obvious how the Half-Day/Full-Day Permission figure was arrived at.
    private Double surplusHoursSnapshot;
}