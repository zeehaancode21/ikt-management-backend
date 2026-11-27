package com.example.backend.dto;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * RFI numbers of ONE project, for the RFI Dashboard "Projects" section.
 *
 * waiting / replied / closed use the same status groups as the dashboard itself
 * (see RfiSummaryService). {@code other} = everything else (drafts, cancelled, internal funnel...).
 * {@code urgent} = waiting RFIs whose priority is HIGH or URGENT.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RfiProjectSummaryDto {

    private String projectName;
    private int total;
    private int waiting;
    private int replied;
    private int closed;
    private int other;
    private int urgent;

    /** Creation time of the longest-waiting RFI (null when nothing is waiting). The client turns it into "days". */
    private LocalDateTime oldestWaitingAt;
}