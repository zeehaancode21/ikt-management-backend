package com.example.backend.entity;

/**
 * Complete RFI lifecycle statuses supporting the steel detailing workflow.
 *
 * Every new RFI (internal or external) starts as OPEN. SENT is the OLD name of that
 * state; it is kept only so records created before OPEN existed still load.
 * Treat SENT exactly like OPEN everywhere.
 *
 * Users can transition to OUTSTANDING, UNDER_REVIEW, REOPEN, CANCEL at any point.
 *
 * Internal-RFI funnel (Drafter -> Checker -> Owner -> Client) adds two statuses:
 *   INTERNAL_APPROVED - the Checker approved the INTERNAL RFI ("Approved (Internal)").
 *                       Terminal for the internal record; it is linked to the generated draft.
 *   PARTIALLY_ANSWERED - the receiver answered only SOME of the questions; the rest is still open.
 *                       Set by hand (like UNDER_REVIEW / OUTSTANDING), also usable by the Checker when
 *                       sending an internal RFI back. A new reply from the client moves it on as usual.
 *   DRAFTING          - the auto-generated EXTERNAL draft waiting for the Owner to edit and
 *                       dispatch. Nothing has been emailed to the client yet. Also the status of an
 *                       iRFI created with the "draft route" (sent to an Owner as a draft, no Checker review).
 */
public enum RfiStatus {
    DRAFT,
    SUBMITTED,
    ISSUED,
    AWAITING_RESPONSE,
    RESPONSE_RECEIVED,
    UNDER_REVIEW,
    OUTSTANDING,
    CLOSED,
    REOPENED,
    CANCELLED,
    RESUBMITTED,
    SENT,
    OPEN,
    INTERNAL_APPROVED,
    DRAFTING,
    PARTIALLY_ANSWERED
}