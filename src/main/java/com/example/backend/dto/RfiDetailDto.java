package com.example.backend.dto;

import java.util.List;

import com.example.backend.entity.Rfi;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One RFI together with its timeline, for the "open RFI" popup.
 *
 * The popup used to make two separate requests (the RFI, then its history). Each request pays for the
 * login check, the access checks and a network round-trip, so both are now answered by ONE call:
 * GET /api/project-status/{project}/rfis/{id}/detail
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RfiDetailDto {

    /** The full RFI (including its email body), already marked for the viewer (participantRole, canModify ...). */
    private Rfi rfi;

    /** Chronological timeline, oldest first - the same list GET .../{id}/history returns. */
    private List<RfiTimelineEventDto> history;
}