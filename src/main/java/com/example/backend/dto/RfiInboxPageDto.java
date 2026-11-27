package com.example.backend.dto;

import java.util.ArrayList;
import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One page of "Link from Inbox" results. Built on the fly from Gmail metadata and NEVER stored:
 * nothing is written to the database until the user links a message to the RFI.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RfiInboxPageDto {

    /** Messages of this page (already filtered; newest first). */
    private List<Item> items = new ArrayList<>();

    /** Pass this back as pageToken to get the next page; null = no more. */
    private String nextPageToken;

    /** The scope that was really applied (PARTICIPANTS may fall back, DOMAIN may fall back to PARTICIPANTS). */
    private String appliedScope;

    /** Plain-language description of the filter, shown above the list. */
    private String appliedFilterText;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Item {
        /** Gmail message id in the caller's mailbox. */
        private String messageId;
        private String threadId;
        private String fromName;
        private String fromEmail;
        private String to;
        private String subject;
        private String snippet;
        /** ISO-8601 local date-time. */
        private String date;
        /** True when the mail is a multipart/mixed message (usually means it carries files). */
        private boolean likelyHasAttachments;
        /** True when the sender is on this RFI's To / CC list. */
        private boolean fromParticipant;
        /** True when this Gmail message is already stored in the app (under any RFI). */
        private boolean alreadyLinked;
        /** RFI number it is stored under, when alreadyLinked. */
        private String linkedRfiNumber;
        /** True when it is stored under THIS RFI. */
        private boolean linkedToThisRfi;
    }
}