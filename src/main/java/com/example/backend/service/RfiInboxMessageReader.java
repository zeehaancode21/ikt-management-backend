package com.example.backend.service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.example.backend.dto.RfiInboxMessageDto;
import com.google.api.services.gmail.Gmail;
import com.google.api.services.gmail.model.Message;
import com.google.api.services.gmail.model.MessagePart;
import com.google.api.services.gmail.model.MessagePartBody;
import com.google.api.services.gmail.model.MessagePartHeader;

/**
 * Reads ONE Gmail message in full for the Inbox tab's "View" window.
 *
 * Unlike the importer (GmailEmailService.fetchMessageById -> EmailBodyCleaner) this does NOT cut the
 * quoted history and does NOT store anything: the person is only reading the mail before deciding
 * which RFI it belongs to. Size is bounded (text / html caps below).
 */
@Component
public class RfiInboxMessageReader {

    private static final int MAX_TEXT_CHARS = 200_000;
    private static final int MAX_HTML_CHARS = 500_000;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private static final Pattern SCRIPT_BLOCK = Pattern.compile("(?is)<script\\b[^>]*>.*?</script\\s*>");
    private static final Pattern SCRIPT_OPEN = Pattern.compile("(?i)</?script\\b[^>]*>");
    private static final Pattern EVENT_ATTR = Pattern.compile("(?i)\\son[a-z]+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)");
    private static final Pattern JS_URL = Pattern.compile("(?i)(href|src)\\s*=\\s*([\"']?)\\s*javascript:");

    public RfiInboxMessageDto read(String messageId, String refreshToken, String clientId, String clientSecret)
            throws Exception {
        Gmail gmail = GmailEmailService.clientFor(refreshToken, clientId, clientSecret);
        Message msg = gmail.users().messages().get("me", messageId).setFormat("full").execute();

        RfiInboxMessageDto dto = new RfiInboxMessageDto();
        dto.setMessageId(msg.getId());
        dto.setThreadId(msg.getThreadId());

        MessagePart payload = msg.getPayload();
        if (payload == null) {
            dto.setBodyText("");
            return dto;
        }

        List<MessagePartHeader> headers = payload.getHeaders();
        if (headers != null) {
            for (MessagePartHeader h : headers) {
                String name = h.getName();
                String value = h.getValue();
                if ("From".equalsIgnoreCase(name)) {
                    dto.setFrom(value);
                } else if ("To".equalsIgnoreCase(name)) {
                    dto.setTo(value);
                } else if ("Cc".equalsIgnoreCase(name)) {
                    dto.setCc(value);
                } else if ("Subject".equalsIgnoreCase(name)) {
                    dto.setSubject(value);
                }
            }
        }
        if (msg.getInternalDate() != null) {
            dto.setDate(LocalDateTime.ofInstant(Instant.ofEpochMilli(msg.getInternalDate()), ZoneId.systemDefault())
                    .format(ISO));
        }

        String plain = findBody(gmail, messageId, payload, "text/plain");
        String html = findBody(gmail, messageId, payload, "text/html");

        boolean truncated = false;
        String text;
        if (plain != null && !plain.isBlank()) {
            text = plain;
        } else if (html != null && !html.isBlank()) {
            text = EmailBodyCleaner.htmlToText(html);
        } else {
            text = "";
        }
        text = text.replace("\r\n", "\n");
        if (text.length() > MAX_TEXT_CHARS) {
            text = EmailBodyCleaner.cap(text, MAX_TEXT_CHARS);
            truncated = true;
        }
        dto.setBodyText(text);

        if (html != null && !html.isBlank()) {
            if (html.length() > MAX_HTML_CHARS) {
                // cutting HTML mid-tag is ugly: fall back to the (already converted) text
                truncated = true;
            } else {
                dto.setBodyHtml(sanitizeHtml(html));
            }
        }
        dto.setTruncated(truncated);

        collectAttachments(payload, dto.getAttachments());
        return dto;
    }

    /** First non-empty body of the given MIME type (depth first). Attached files are never bodies. */
    private String findBody(Gmail gmail, String messageId, MessagePart part, String mimeType) throws Exception {
        if (part == null) {
            return null;
        }
        boolean isAttachment = part.getFilename() != null && !part.getFilename().isEmpty();
        if (!isAttachment && mimeType.equalsIgnoreCase(part.getMimeType())) {
            MessagePartBody body = part.getBody();
            if (body != null) {
                byte[] bytes = null;
                if (body.getData() != null) {
                    bytes = Base64.getUrlDecoder().decode(body.getData());
                } else if (body.getAttachmentId() != null) {
                    // big bodies are not inlined by Gmail: fetch them by attachment id
                    MessagePartBody big = gmail.users().messages().attachments()
                            .get("me", messageId, body.getAttachmentId()).execute();
                    if (big != null && big.getData() != null) {
                        bytes = Base64.getUrlDecoder().decode(big.getData());
                    }
                }
                if (bytes != null && bytes.length > 0) {
                    return new String(bytes, GmailEmailService.charsetOf(part));
                }
            }
        }
        if (part.getParts() != null) {
            for (MessagePart sub : part.getParts()) {
                String found = findBody(gmail, messageId, sub, mimeType);
                if (found != null && !found.isBlank()) {
                    return found;
                }
            }
        }
        return null;
    }

    private void collectAttachments(MessagePart part, List<RfiInboxMessageDto.Attachment> out) {
        if (part == null || part.getParts() == null) {
            return;
        }
        for (MessagePart sub : part.getParts()) {
            String filename = sub.getFilename();
            if (filename != null && !filename.isEmpty()) {
                long size = sub.getBody() != null && sub.getBody().getSize() != null
                        ? sub.getBody().getSize().longValue() : 0L;
                out.add(new RfiInboxMessageDto.Attachment(filename, sub.getMimeType(), size));
            }
            collectAttachments(sub, out);
        }
    }

    /**
     * Defence in depth: the browser shows this inside an iframe with sandbox (no scripts at all) and a
     * CSP, but scripts, inline event handlers and javascript: links are removed here as well.
     */
    static String sanitizeHtml(String html) {
        String s = SCRIPT_BLOCK.matcher(html).replaceAll("");
        s = SCRIPT_OPEN.matcher(s).replaceAll("");
        s = EVENT_ATTR.matcher(s).replaceAll("");
        s = JS_URL.matcher(s).replaceAll("$1=$2#blocked:");
        return s;
    }
}