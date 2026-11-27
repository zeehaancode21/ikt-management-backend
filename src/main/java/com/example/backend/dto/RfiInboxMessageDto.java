package com.example.backend.dto;

import java.util.ArrayList;
import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * ONE inbox email in full (headers + the real body), for the "View" window of the Inbox tab.
 * Built on the fly from Gmail and NEVER stored. The list endpoint (RfiInboxPageDto) only carries
 * Gmail's ~200 character snippet; this is what the View window loads when a mail is opened.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RfiInboxMessageDto {

    private String messageId;
    private String threadId;
    private String from;
    private String to;
    private String cc;
    private String subject;
    /** ISO-8601 local date-time. */
    private String date;

    /** Full plain-text body (HTML-only mail is converted to text). Quoted history is KEPT. Capped. */
    private String bodyText;

    /** HTML body when the mail has one (render ONLY inside a sandboxed iframe). Scripts are removed. */
    private String bodyHtml;

    /** True when bodyText / bodyHtml was cut because the mail is very large. */
    private boolean truncated;

    private List<Attachment> attachments = new ArrayList<>();

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Attachment {
        private String filename;
        private String mimeType;
        private long size;
    }
}