package com.example.backend.service;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.google.api.services.gmail.model.MessagePartBody;
import com.google.api.client.http.HttpResponseException;
import com.google.api.client.googleapis.batch.BatchRequest;
import com.google.api.client.googleapis.batch.json.JsonBatchCallback;
import com.google.api.client.googleapis.json.GoogleJsonError;
import com.google.api.client.http.HttpHeaders;
import com.fasterxml.jackson.core.Base64Variant;
import com.fasterxml.jackson.core.Base64Variants;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import com.google.api.client.googleapis.auth.oauth2.GoogleCredential;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.gmail.Gmail;
import com.google.api.services.gmail.model.Message;
import com.google.api.services.gmail.model.MessagePart;
import com.google.api.services.gmail.model.MessagePartHeader;
import com.google.api.services.gmail.model.Thread;

import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.util.ByteArrayDataSource;

import lombok.extern.slf4j.Slf4j;

/**
 * Gmail API service for sending and fetching RFI emails.
 * Handles OAuth 2.0 authentication and Gmail API operations.
 */
@Service
@Slf4j
public class GmailEmailService {

    // These application.properties values are now only a LEGACY fallback —
    // used only if a caller doesn't pass its own senderClientId/
    // senderClientSecret (see sendWithAttachment/sendReplyInThread below).
    // Every normal RFI send now supplies the ACTING USER's own Client ID/
    // Secret from their RFI Settings (RfiSettings.gmailClientId /
    // gmailClientSecret), so application.properties no longer needs to be
    // configured at all for RFI sending to work.
    @Value("${gmail.client-id:}")
    private String clientId;

    @Value("${gmail.client-secret:}")
    private String clientSecret;

    @Value("${gmail.refresh-token:}")
    private String refreshToken;

    @Value("${gmail.from-email:}")
    private String fromEmail;

    @Value("${gmail.from-name:RFI Notifications}")
    private String fromName;

    // ── Sending ──────────────────────────────────────────────────────────

        /**
     * Sends a plain-text email with a single attachment via Gmail API.
     * Returns the sent message ID and thread ID for tracking.
     * 
     * @param toEmail recipient email
     * @param subject email subject
     * @param bodyText email body
     * @param attachmentBytes file bytes
     * @param attachmentFilename filename
     * @param attachmentContentType MIME type
     * @param replyToEmail optional Reply-To address
     * @param ccEmails optional list of CC recipient addresses (may be null/empty)
     * @param senderRefreshToken the OAuth refresh token for the account this RFI should
     *                           actually be SENT FROM — i.e. the current user's own
     *                           connected Gmail account (RfiSettings.gmailRefreshToken,
     *                           decrypted). Pass null/blank to fall back to the single
     *                           globally-configured GMAIL_REFRESH_TOKEN (legacy behavior).
     * @param senderFromEmail the Gmail address matching senderRefreshToken. Pass
     *                        null/blank to fall back to GMAIL_FROM_EMAIL.
     * @param senderFromName the display name to show on the "From" header —
     *                       i.e. the ACTING USER's own name (e.g. "Jane Doe"),
     *                       not one name shared by everyone. Pass null/blank
     *                       to fall back to the single globally-configured
     *                       GMAIL_FROM_NAME (legacy behavior).
     * @param senderClientId the OAuth Client ID from the acting user's OWN
     *                       RFI Settings (RfiSettings.gmailClientId). Pass
     *                       null/blank to fall back to the legacy global
     *                       GMAIL_CLIENT_ID.
     * @param senderClientSecret the OAuth Client Secret matching
     *                           senderClientId (RfiSettings.gmailClientSecret,
     *                           decrypted). Pass null/blank to fall back to
     *                           the legacy global GMAIL_CLIENT_SECRET.
     * @return GmailSendResult with message ID and thread ID
     */
    public GmailSendResult sendWithAttachment(
            String toEmail,
            String subject,
            String bodyText,
            byte[] attachmentBytes,
            String attachmentFilename,
            String attachmentContentType,
            String replyToEmail,
            List<String> ccEmails,
            String senderRefreshToken,
            String senderFromEmail,
            String senderFromName,
            String senderClientId,
            String senderClientSecret
    ) throws Exception {
        // Per-user token/email/name/client-id/client-secret take priority;
        // only fall back to the single global application.properties values
        // when the caller didn't supply its own (keeps any other,
        // not-yet-updated caller working exactly as before).
        String tokenToUse = (senderRefreshToken != null && !senderRefreshToken.isBlank())
                ? senderRefreshToken : refreshToken;
        String fromToUse = (senderFromEmail != null && !senderFromEmail.isBlank())
                ? senderFromEmail : fromEmail;
        String fromNameToUse = (senderFromName != null && !senderFromName.isBlank())
                ? senderFromName : fromName;
        String clientIdToUse = (senderClientId != null && !senderClientId.isBlank())
                ? senderClientId : clientId;
        String clientSecretToUse = (senderClientSecret != null && !senderClientSecret.isBlank())
                ? senderClientSecret : clientSecret;

        if (clientIdToUse == null || clientIdToUse.isBlank()
                || clientSecretToUse == null || clientSecretToUse.isBlank()) {
            throw new Exception("Gmail API OAuth client is not configured — add your Client ID "
                    + "and Client Secret in RFI Settings");
        }
        if (tokenToUse == null || tokenToUse.isBlank()) {
            throw new Exception("No Gmail refresh token available to send with — neither a "
                    + "per-user token nor the fallback GMAIL_REFRESH_TOKEN is set");
        }
        if (fromToUse == null || fromToUse.isBlank()) {
            throw new Exception("No Gmail sender address available — neither a per-user "
                    + "Gmail email nor the fallback GMAIL_FROM_EMAIL is set");
        }

        Gmail gmail = buildGmailService(tokenToUse, clientIdToUse, clientSecretToUse);

        MimeMessage mimeMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        mimeMessage.setFrom(new InternetAddress(fromToUse, fromNameToUse));
        mimeMessage.addRecipients(jakarta.mail.Message.RecipientType.TO, InternetAddress.parse(toEmail));
        mimeMessage.setSubject(subject, "UTF-8");
        if (replyToEmail != null && !replyToEmail.isBlank()) {
            mimeMessage.setReplyTo(new InternetAddress[]{new InternetAddress(replyToEmail)});
        }
        if (ccEmails != null) {
            for (String cc : ccEmails) {
                if (cc != null && !cc.isBlank()) {
                    mimeMessage.addRecipient(jakarta.mail.Message.RecipientType.CC, new InternetAddress(cc.trim()));
                }
            }
        }

        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText(bodyText, "UTF-8");

        MimeBodyPart attachmentPart = new MimeBodyPart();
        attachmentPart.setDataHandler(new jakarta.activation.DataHandler(
                new ByteArrayDataSource(attachmentBytes,
                        attachmentContentType != null ? attachmentContentType : "application/pdf")));
        attachmentPart.setFileName(attachmentFilename);

        MimeMultipart multipart = new MimeMultipart();
        multipart.addBodyPart(textPart);
        multipart.addBodyPart(attachmentPart);
        mimeMessage.setContent(multipart);

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        mimeMessage.writeTo(buffer);
        String encodedEmail = Base64.getUrlEncoder().encodeToString(buffer.toByteArray());

        Message message = new Message();
        message.setRaw(encodedEmail);

        try {
            Message sentMessage = gmail.users().messages().send("me", message).execute();
            log.info("Email sent successfully. Message ID: {}, Thread ID: {}", 
                    sentMessage.getId(), sentMessage.getThreadId());
            
            return new GmailSendResult(sentMessage.getId(), sentMessage.getThreadId());
        } catch (Exception e) {
            log.error("Gmail API error sending message: {}", e.getMessage());
            throw new Exception("Gmail API error: " + e.getMessage(), e);
        }
    }

    /**
     * Sends a reply into an EXISTING Gmail thread (used for RFI resubmit / reopen).
     *
     * HOW GMAIL DECIDES WHAT THREAD A MESSAGE BELONGS TO
     * Passing threadId is NOT enough on its own. Gmail only accepts the threadId if
     *   (a) the RFC 822 "In-Reply-To" / "References" headers point at a REAL
     *       "Message-ID" header that exists in that thread, AND
     *   (b) the Subject matches the thread's subject (ignoring Re:/Fwd: prefixes).
     * Otherwise it silently starts a brand-new thread.
     *
     * The old code built In-Reply-To as "<" + gmailInternalId + "@mail.gmail.com>".
     * Gmail's internal id (e.g. 18c3f9a...) is NOT the Message-ID header, so that
     * value never matched anything. This version therefore reads the real headers
     * (Message-ID, References, Subject) from the thread via the Gmail API and
     * builds the reply from those.
     *
     * @param inReplyToGmailMessageId Gmail INTERNAL id of the message being replied to
     *                                (RfiEmailMessage.gmailMessageId). May be null/blank
     *                                or not found in the thread - then the LAST message
     *                                of the thread is used.
     * @param gmailThreadId the existing Gmail thread id (required)
     * @param subject       only used as a fallback if the thread's own subject can't be read
     *                      (the thread's real subject always wins, so grouping is guaranteed)
     * @return GmailSendResult with the new message id and the thread id Gmail put it in
     */
    public GmailSendResult sendReplyInThread(
            String toEmail,
            String subject,
            String bodyText,
            List<byte[]> attachmentBytesList,
            List<String> attachmentFilenames,
            List<String> attachmentContentTypes,
            String replyToEmail,
            List<String> ccEmails,
            String gmailThreadId,
            String inReplyToGmailMessageId,
            String senderRefreshToken,
            String senderFromEmail,
            String senderFromName,
            String senderClientId,
            String senderClientSecret
    ) throws Exception {
        if (gmailThreadId == null || gmailThreadId.isBlank()) {
            throw new Exception("Cannot reply in thread: Gmail thread id is missing");
        }

        String tokenToUse = (senderRefreshToken != null && !senderRefreshToken.isBlank())
                ? senderRefreshToken : refreshToken;
        String fromToUse = (senderFromEmail != null && !senderFromEmail.isBlank())
                ? senderFromEmail : fromEmail;
        String fromNameToUse = (senderFromName != null && !senderFromName.isBlank())
                ? senderFromName : fromName;
        String clientIdToUse = (senderClientId != null && !senderClientId.isBlank())
                ? senderClientId : clientId;
        String clientSecretToUse = (senderClientSecret != null && !senderClientSecret.isBlank())
                ? senderClientSecret : clientSecret;

        if (clientIdToUse == null || clientIdToUse.isBlank()
                || clientSecretToUse == null || clientSecretToUse.isBlank()) {
            throw new Exception("Gmail API OAuth client is not configured — add your Client ID "
                    + "and Client Secret in RFI Settings");
        }
        if (tokenToUse == null || tokenToUse.isBlank()) {
            throw new Exception("No Gmail refresh token available to send with — neither a "
                    + "per-user token nor the fallback GMAIL_REFRESH_TOKEN is set");
        }
        if (fromToUse == null || fromToUse.isBlank()) {
            throw new Exception("No Gmail sender address available — neither a per-user "
                    + "Gmail email nor the fallback GMAIL_FROM_EMAIL is set");
        }

        Gmail gmail = buildGmailService(tokenToUse, clientIdToUse, clientSecretToUse);

        // ── 1. Read the REAL threading headers from the existing thread ────────
        ThreadReplyInfo info = loadThreadReplyInfo(gmail, gmailThreadId, inReplyToGmailMessageId);

        String finalSubject = (info.threadSubject != null && !info.threadSubject.isBlank())
                ? "Re: " + stripReplyPrefix(info.threadSubject)
                : subject;

        // ── 2. Build the MIME message ──────────────────────────────────────────
        MimeMessage mimeMessage = new MimeMessage(Session.getDefaultInstance(new Properties()));
        mimeMessage.setFrom(new InternetAddress(fromToUse, fromNameToUse));
        mimeMessage.addRecipients(jakarta.mail.Message.RecipientType.TO, InternetAddress.parse(toEmail));
        mimeMessage.setSubject(finalSubject, "UTF-8");
        if (replyToEmail != null && !replyToEmail.isBlank()) {
            mimeMessage.setReplyTo(new InternetAddress[]{new InternetAddress(replyToEmail)});
        }
        if (ccEmails != null) {
            for (String cc : ccEmails) {
                if (cc != null && !cc.isBlank()) {
                    mimeMessage.addRecipient(jakarta.mail.Message.RecipientType.CC, new InternetAddress(cc.trim()));
                }
            }
        }

        // The two headers Gmail actually uses to thread — real Message-IDs, with angle brackets.
        mimeMessage.setHeader("In-Reply-To", info.inReplyToHeader);
        mimeMessage.setHeader("References", info.referencesHeader);

        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText(bodyText, "UTF-8");

        MimeMultipart multipart = new MimeMultipart();
        multipart.addBodyPart(textPart);

        int attachmentCount = attachmentBytesList != null ? attachmentBytesList.size() : 0;
        for (int i = 0; i < attachmentCount; i++) {
            MimeBodyPart attachmentPart = new MimeBodyPart();
            String contentType = (attachmentContentTypes != null && i < attachmentContentTypes.size())
                    ? attachmentContentTypes.get(i) : null;
            attachmentPart.setDataHandler(new jakarta.activation.DataHandler(
                    new ByteArrayDataSource(attachmentBytesList.get(i),
                            contentType != null ? contentType : "application/octet-stream")));
            attachmentPart.setFileName(attachmentFilenames.get(i));
            multipart.addBodyPart(attachmentPart);
        }

        mimeMessage.setContent(multipart);

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        mimeMessage.writeTo(buffer);
        String encodedEmail = Base64.getUrlEncoder().encodeToString(buffer.toByteArray());

        // ── 3. Send with the threadId + matching headers + matching subject ────
        Message message = new Message();
        message.setRaw(encodedEmail);
        message.setThreadId(gmailThreadId);

        try {
            Message sentMessage = gmail.users().messages().send("me", message).execute();
            log.info("Reply sent. Message ID: {}, Thread ID: {} (requested thread: {}), In-Reply-To: {}",
                    sentMessage.getId(), sentMessage.getThreadId(), gmailThreadId, info.inReplyToHeader);

            if (!gmailThreadId.equals(sentMessage.getThreadId())) {
                log.error("THREAD MISMATCH: asked for thread {} but Gmail placed the message in {}",
                        gmailThreadId, sentMessage.getThreadId());
            }

            return new GmailSendResult(sentMessage.getId(), sentMessage.getThreadId());
        } catch (Exception e) {
            log.error("Gmail API error sending reply: {}", e.getMessage());
            throw new Exception("Gmail API error: " + e.getMessage(), e);
        }
    }

    /**
     * Reads the RFC 5322 Message-ID header of a message in the given account's mailbox.
     * Returns null (never throws) if it cannot be read — the caller then simply has no
     * Message-ID to de-duplicate on.
     */
    public String fetchRfcMessageId(String gmailMessageId, String refreshTokenToUse,
                                    String clientIdToUse, String clientSecretToUse) {
        try {
            Gmail gmail = buildGmailService(refreshTokenToUse, clientIdToUse, clientSecretToUse);
            Message m = gmail.users().messages().get("me", gmailMessageId)
                    .setFormat("metadata")
                    .setMetadataHeaders(java.util.Arrays.asList("Message-ID"))
                    .execute();
            String v = headerValue(m.getPayload(), "Message-ID");
            return v != null ? toAngleId(v) : null;
        } catch (Exception e) {
            log.warn("Could not read Message-ID of sent message {}: {}", gmailMessageId, e.getMessage());
            return null;
        }
    }

    // ── Reply-threading helpers ──────────────────────────────────────────

    /** Real threading data read from an existing Gmail thread. */
    private static final class ThreadReplyInfo {
        String threadSubject;      // subject of the first message in the thread
        String inReplyToHeader;    // "<real-message-id@...>" of the message we reply to
        String referencesHeader;   // that message's References chain + its own Message-ID
    }

    /**
     * Fetches ONLY the headers we need (format=metadata) for every message in the
     * thread and derives In-Reply-To / References / Subject from the real data.
     */
    private ThreadReplyInfo loadThreadReplyInfo(Gmail gmail, String threadId, String anchorGmailId) throws Exception {
        Thread thread;
        try {
            thread = gmail.users().threads().get("me", threadId)
                    .setFormat("metadata")
                    .setMetadataHeaders(java.util.Arrays.asList("Message-ID", "References", "In-Reply-To", "Subject"))
                    .execute();
        } catch (Exception e) {
            throw new Exception("Could not read Gmail thread " + threadId + " to reply into it. "
                    + "The thread must exist in the mailbox of the account sending this reply "
                    + "(the account that originally sent the RFI). Cause: " + e.getMessage(), e);
        }

        List<Message> msgs = thread.getMessages();
        if (msgs == null || msgs.isEmpty()) {
            throw new Exception("Gmail thread " + threadId + " has no messages — cannot reply into it");
        }

        // Anchor = the message we're replying to (matched by Gmail internal id), else the newest one.
        Message anchor = msgs.get(msgs.size() - 1);
        if (anchorGmailId != null && !anchorGmailId.isBlank()) {
            for (Message m : msgs) {
                if (anchorGmailId.equals(m.getId())) {
                    anchor = m;
                    break;
                }
            }
        }

        String anchorMessageId = headerValue(anchor.getPayload(), "Message-ID");
        if (anchorMessageId == null) {
            throw new Exception("The message being replied to (" + anchor.getId()
                    + ") has no Message-ID header — cannot thread the reply");
        }
        anchorMessageId = toAngleId(anchorMessageId);

        // References = anchor's own References chain + anchor's Message-ID (RFC 5322 §3.6.4)
        String existingRefs = headerValue(anchor.getPayload(), "References");
        List<String> refIds = new ArrayList<>();
        if (existingRefs != null) {
            for (String token : existingRefs.split("\\s+")) {
                if (!token.isBlank() && !refIds.contains(token)) {
                    refIds.add(token);
                }
            }
        }
        if (!refIds.contains(anchorMessageId)) {
            refIds.add(anchorMessageId);
        }
        // Keep the header well under the 998-char line limit: first id + most recent 9.
        if (refIds.size() > 10) {
            List<String> trimmed = new ArrayList<>();
            trimmed.add(refIds.get(0));
            trimmed.addAll(refIds.subList(refIds.size() - 9, refIds.size()));
            refIds = trimmed;
        }

        ThreadReplyInfo info = new ThreadReplyInfo();
        info.inReplyToHeader = anchorMessageId;
        info.referencesHeader = String.join(" ", refIds);
        info.threadSubject = headerValue(msgs.get(0).getPayload(), "Subject");
        return info;
    }

    /** Case-insensitive header lookup; unfolds multi-line values. Null if absent/blank. */
    private static String headerValue(MessagePart payload, String name) {
        if (payload == null || payload.getHeaders() == null) {
            return null;
        }
        for (MessagePartHeader h : payload.getHeaders()) {
            if (name.equalsIgnoreCase(h.getName()) && h.getValue() != null && !h.getValue().isBlank()) {
                return h.getValue().replaceAll("\\s+", " ").trim();
            }
        }
        return null;
    }

    /** Ensures a Message-ID is wrapped in angle brackets. */
    private static String toAngleId(String id) {
        String t = id.trim();
        if (!t.startsWith("<")) {
            t = "<" + t;
        }
        if (!t.endsWith(">")) {
            t = t + ">";
        }
        return t;
    }

    /** "Re: Re: Fwd: X" -> "X" */
    private static String stripReplyPrefix(String subject) {
        return subject.replaceFirst("(?i)^\\s*((re|fw|fwd)\\s*:\\s*)+", "").trim();
    }

    // ── Fetching ─────────────────────────────────────────────────────────

    /**
     * Fetches all messages in a Gmail thread.
     * Used by RfiGmailSyncService to retrieve replies to an RFI email.
     * 
     * @param threadId Gmail thread ID
     * @return List of GmailFetchedMessage objects
     */
    /**
     * Fetches all messages in a Gmail thread, using the single legacy
     * globally-configured account. Kept only for any not-yet-updated
     * caller — RfiGmailSyncService now calls the per-user overload below.
     */
    public List<GmailFetchedMessage> fetchThreadMessages(String threadId) throws Exception {
        return fetchThreadMessages(threadId, refreshToken, clientId, clientSecret);
    }

    /**
     * Fetches all messages in a Gmail thread, authenticating as a SPECIFIC
     * account (that RFI's own sender's RFI Settings) rather than the
     * single global one. Falls back to the legacy global values for any
     * parameter left null/blank.
     *
     * @param threadId Gmail thread ID
     * @param refreshTokenToUse the sender's own OAuth refresh token
     * @param clientIdToUse the sender's own OAuth Client ID
     * @param clientSecretToUse the sender's own OAuth Client Secret
     * @return List of GmailFetchedMessage objects
     */
    public List<GmailFetchedMessage> fetchThreadMessages(
            String threadId, String refreshTokenToUse, String clientIdToUse, String clientSecretToUse) throws Exception {
        if (threadId == null || threadId.isBlank()) {
            return new ArrayList<>();
        }

        Gmail gmail = buildGmailService(
                (refreshTokenToUse != null && !refreshTokenToUse.isBlank()) ? refreshTokenToUse : refreshToken,
                (clientIdToUse != null && !clientIdToUse.isBlank()) ? clientIdToUse : clientId,
                (clientSecretToUse != null && !clientSecretToUse.isBlank()) ? clientSecretToUse : clientSecret);

        try {
            Thread thread = gmail.users().threads().get("me", threadId)
                    .setFormat("full")
                    .execute();

            List<GmailFetchedMessage> messages = new ArrayList<>();
            for (Message msg : thread.getMessages()) {
                GmailFetchedMessage fetchedMsg = parseGmailMessage(msg);
                messages.add(fetchedMsg);
            }

            log.debug("Fetched {} messages from thread {}", messages.size(), threadId);
            return messages;
        } catch (Exception e) {
            log.error("Error fetching Gmail thread {}: {}", threadId, e.getMessage());
            throw e;
        }
    }

    /**
     * Searches Gmail for threads matching a subject line.
     * Used as a fallback for RFIs that predate thread ID tracking.
     * 
     * @param subject email subject to search for
     * @return List of matching Gmail thread IDs
     */
    /**
     * Searches Gmail for threads matching a subject line, using the single
     * legacy globally-configured account. Kept only for any not-yet-updated
     * caller — RfiGmailSyncService now calls the per-user overload below.
     */
    public List<String> searchThreadIdsBySubject(String subject) throws Exception {
        return searchThreadIdsBySubject(subject, refreshToken, clientId, clientSecret);
    }

    /**
     * Searches Gmail for threads matching a subject line, authenticating as
     * a SPECIFIC account (that RFI's own sender's RFI Settings).
     * Used as a fallback for RFIs that predate thread ID tracking.
     * 
     * @param subject email subject to search for
     * @param refreshTokenToUse the sender's own OAuth refresh token
     * @param clientIdToUse the sender's own OAuth Client ID
     * @param clientSecretToUse the sender's own OAuth Client Secret
     * @return List of matching Gmail thread IDs
     */
    public List<String> searchThreadIdsBySubject(
            String subject, String refreshTokenToUse, String clientIdToUse, String clientSecretToUse) throws Exception {
        Gmail gmail = buildGmailService(
                (refreshTokenToUse != null && !refreshTokenToUse.isBlank()) ? refreshTokenToUse : refreshToken,
                (clientIdToUse != null && !clientIdToUse.isBlank()) ? clientIdToUse : clientId,
                (clientSecretToUse != null && !clientSecretToUse.isBlank()) ? clientSecretToUse : clientSecret);
        List<String> threadIds = new ArrayList<>();

        try {
            String query = "subject:\"" + escapeGmailSearchQuery(subject) + "\"";
            com.google.api.services.gmail.model.ListThreadsResponse response = 
                    gmail.users().threads().list("me")
                            .setQ(query)
                            .setMaxResults(10L)
                            .execute();

            if (response.getThreads() != null) {
                for (Thread thread : response.getThreads()) {
                    threadIds.add(thread.getId());
                }
            }

            log.debug("Subject search for '{}' returned {} thread(s)", subject, threadIds.size());
            return threadIds;
        } catch (Exception e) {
            log.error("Error searching Gmail for subject '{}': {}", subject, e.getMessage());
            throw e;
        }
    }

    /** Just the ids of a Gmail message — nothing is downloaded. */
    public record MessageRef(String messageId, String threadId) {
    }

    /**
     * Cheap "anything new?" probe used by the automatic reply check: ONE Gmail
     * call that returns only message/thread ids of mail NOT sent by this account
     * since the given time. No bodies, no attachments, no per-thread fetch.
     */
    public List<MessageRef> listRecentIncomingRefs(
            String refreshTokenToUse, String clientIdToUse, String clientSecretToUse,
            long afterEpochSeconds, int max) throws Exception {
        Gmail gmail = buildGmailService(
                (refreshTokenToUse != null && !refreshTokenToUse.isBlank()) ? refreshTokenToUse : refreshToken,
                (clientIdToUse != null && !clientIdToUse.isBlank()) ? clientIdToUse : clientId,
                (clientSecretToUse != null && !clientSecretToUse.isBlank()) ? clientSecretToUse : clientSecret);

        // Page through the results (Gmail returns max 100 per page, newest first) so a busy
        // inbox cannot push a real reply out of the window and make it get skipped.
        List<MessageRef> refs = new ArrayList<>();
        String pageToken = null;
        do {
            com.google.api.services.gmail.model.ListMessagesResponse response = gmail.users().messages().list("me")
                    .setQ("-from:me after:" + afterEpochSeconds)
                    .setMaxResults((long) Math.min(100, Math.max(1, max - refs.size())))
                    .setPageToken(pageToken)
                    .execute();
            if (response.getMessages() != null) {
                for (Message m : response.getMessages()) {
                    refs.add(new MessageRef(m.getId(), m.getThreadId()));
                }
            }
            pageToken = response.getNextPageToken();
        } while (pageToken != null && refs.size() < max);
        return refs;
    }

    // ── "Link from Inbox": browse the caller's own mailbox and pick mails to attach to an RFI ──
    //
    // Cost model (why this is cheap for the server and the database):
    //   * the FILTERING is done by Gmail itself (search query), so we never pull the inbox;
    //   * only ONE page (default 15) is read, as headers + snippet (format=metadata) in ONE
    //     batched HTTP call - no bodies, no attachments;
    //   * nothing is cached and nothing is saved here. A mail is only stored when the user
    //     links it (see RfiInboxLinkService), and even then attachments stay in Gmail as pointers.

    /** Header-only view of one mailbox message. Never stored. */
    public record InboxMessageMeta(String messageId, String threadId, String from, String to, String cc,
                                   String subject, String snippet, LocalDateTime date,
                                   boolean likelyHasAttachments, boolean bulk) {
    }

    /** One page of header-only messages plus Gmail's token for the next page (null = last page). */
    public record InboxMetaPage(List<InboxMessageMeta> items, String nextPageToken) {
    }

    /** Only the parts of a message the Inbox list reads (the answer is a lot smaller). */
    private static final String INBOX_META_FIELDS = "id,threadId,internalDate,snippet,payload(headers)";

    private static final List<String> INBOX_META_HEADERS = java.util.Arrays.asList(
            "From", "To", "Cc", "Subject", "Content-Type", "List-Unsubscribe", "Precedence", "Auto-Submitted");

    /**
     * Lists ONE page of messages matching a Gmail search query, header-only.
     *
     * @param query     Gmail search query (built by RfiInboxLinkService)
     * @param pageToken Gmail page token from the previous page, or null for the first page
     * @param pageSize  messages per page (clamped to 1..50)
     */
    public InboxMetaPage listInboxPage(
            String refreshTokenToUse, String clientIdToUse, String clientSecretToUse,
            String query, String pageToken, int pageSize) throws Exception {
        Gmail gmail = buildGmailService(
                (refreshTokenToUse != null && !refreshTokenToUse.isBlank()) ? refreshTokenToUse : refreshToken,
                (clientIdToUse != null && !clientIdToUse.isBlank()) ? clientIdToUse : clientId,
                (clientSecretToUse != null && !clientSecretToUse.isBlank()) ? clientSecretToUse : clientSecret);

        com.google.api.services.gmail.model.ListMessagesResponse response = gmail.users().messages().list("me")
                .setQ(query)
                .setFields("messages(id),nextPageToken") // only what we use: smaller, faster answer
                .setMaxResults((long) Math.max(1, Math.min(50, pageSize)))
                .setPageToken(pageToken != null && !pageToken.isBlank() ? pageToken : null)
                .execute();

        List<Message> refs = response.getMessages() != null ? response.getMessages() : new ArrayList<>();
        if (refs.isEmpty()) {
            return new InboxMetaPage(new ArrayList<>(), response.getNextPageToken());
        }

        // Headers of the whole page in ONE batched request (falls back to one call per message).
        Map<String, Message> byId = Collections.synchronizedMap(new java.util.HashMap<>());
        try {
            BatchRequest batch = gmail.batch();
            JsonBatchCallback<Message> callback = new JsonBatchCallback<Message>() {
                @Override
                public void onSuccess(Message m, HttpHeaders responseHeaders) {
                    byId.put(m.getId(), m);
                }

                @Override
                public void onFailure(GoogleJsonError e, HttpHeaders responseHeaders) {
                    log.debug("Inbox metadata fetch failed for one message: {}", e.getMessage());
                }
            };
            for (Message ref : refs) {
                gmail.users().messages().get("me", ref.getId())
                        .setFormat("metadata")
                        .setFields(INBOX_META_FIELDS)
                        .setMetadataHeaders(INBOX_META_HEADERS)
                        .queue(batch, callback);
            }
            batch.execute();
        } catch (Exception batchFailure) {
            log.debug("Batched inbox fetch failed ({}), falling back to single calls", batchFailure.getMessage());
            for (Message ref : refs) {
                if (!byId.containsKey(ref.getId())) {
                    Message m = gmail.users().messages().get("me", ref.getId())
                            .setFormat("metadata")
                            .setFields(INBOX_META_FIELDS)
                            .setMetadataHeaders(INBOX_META_HEADERS)
                            .execute();
                    byId.put(m.getId(), m);
                }
            }
        }

        List<InboxMessageMeta> items = new ArrayList<>();
        for (Message ref : refs) { // keep Gmail's order (newest first)
            Message m = byId.get(ref.getId());
            if (m == null) {
                continue;
            }
            MessagePart payload = m.getPayload();
            String contentType = headerValue(payload, "Content-Type");
            String precedence = headerValue(payload, "Precedence");
            String autoSubmitted = headerValue(payload, "Auto-Submitted");
            boolean bulk = headerValue(payload, "List-Unsubscribe") != null
                    || (precedence != null && precedence.toLowerCase().matches(".*(bulk|list|junk).*"))
                    || (autoSubmitted != null && !autoSubmitted.equalsIgnoreCase("no"));
            LocalDateTime date = m.getInternalDate() != null
                    ? LocalDateTime.ofInstant(Instant.ofEpochMilli(m.getInternalDate()), ZoneId.systemDefault())
                    : null;
            items.add(new InboxMessageMeta(
                    m.getId(), m.getThreadId(),
                    headerValue(payload, "From"), headerValue(payload, "To"), headerValue(payload, "Cc"),
                    headerValue(payload, "Subject"), unescapeSnippet(m.getSnippet()), date,
                    contentType != null && contentType.toLowerCase().startsWith("multipart/mixed"),
                    bulk));
        }
        return new InboxMetaPage(items, response.getNextPageToken());
    }

    /** Gmail snippets come HTML-escaped (&#39; &amp; ...). */
    private static String unescapeSnippet(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&#39;", "'").replace("&quot;", "\"").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&amp;", "&");
    }

    /**
     * Fetches ONE message in full (body text + attachment POINTERS, no file bytes) from the given
     * account's mailbox. Used when the user links an inbox email to an RFI.
     */
    public GmailFetchedMessage fetchMessageById(
            String messageId, String refreshTokenToUse, String clientIdToUse, String clientSecretToUse) throws Exception {
        Gmail gmail = buildGmailService(
                (refreshTokenToUse != null && !refreshTokenToUse.isBlank()) ? refreshTokenToUse : refreshToken,
                (clientIdToUse != null && !clientIdToUse.isBlank()) ? clientIdToUse : clientId,
                (clientSecretToUse != null && !clientSecretToUse.isBlank()) ? clientSecretToUse : clientSecret);
        Message msg = gmail.users().messages().get("me", messageId).setFormat("full").execute();
        return parseGmailMessage(msg);
    }

    /**
     * Fetches the full attachment bytes from a Gmail message.
     * Used by RfiGmailSyncService to download attachments from incoming replies.
     * 
     * @param messageId Gmail message ID
     * @param attachmentId Gmail attachment ID
     * @return The raw attachment bytes
     */
    /**
     * Fetches the full attachment bytes from a Gmail message, using the
     * single legacy globally-configured account. Kept only for any
     * not-yet-updated caller — RfiGmailSyncService now calls the per-user
     * overload below.
     */
    public byte[] fetchAttachmentBytes(String messageId, String attachmentId) throws Exception {
        return fetchAttachmentBytes(messageId, attachmentId, refreshToken, clientId, clientSecret);
    }

    /**
     * Fetches the full attachment bytes from a Gmail message, authenticating
     * as a SPECIFIC account (that RFI's own sender's RFI Settings).
     * Used by RfiGmailSyncService to download attachments from incoming replies.
     * 
     * @param messageId Gmail message ID
     * @param attachmentId Gmail attachment ID
     * @param refreshTokenToUse the sender's own OAuth refresh token
     * @param clientIdToUse the sender's own OAuth Client ID
     * @param clientSecretToUse the sender's own OAuth Client Secret
     * @return The raw attachment bytes
     */
    public byte[] fetchAttachmentBytes(
            String messageId, String attachmentId,
            String refreshTokenToUse, String clientIdToUse, String clientSecretToUse) throws Exception {
        Gmail gmail = buildGmailService(
                (refreshTokenToUse != null && !refreshTokenToUse.isBlank()) ? refreshTokenToUse : refreshToken,
                (clientIdToUse != null && !clientIdToUse.isBlank()) ? clientIdToUse : clientId,
                (clientSecretToUse != null && !clientSecretToUse.isBlank()) ? clientSecretToUse : clientSecret);

        try {
            MessagePartBody attachment = 
                    gmail.users().messages().attachments()
                            .get("me", messageId, attachmentId)
                            .execute();

            String data = attachment.getData();
            if (data != null) {
                return Base64.getUrlDecoder().decode(data);
            }
            return new byte[0];
        } catch (Exception e) {
            log.error("Error fetching attachment {} from message {}: {}", 
                    attachmentId, messageId, e.getMessage());
            throw e;
        }
    }


    // ── Reading attachments straight from Gmail (nothing is stored in our database) ──────────

    /**
     * Lists the files attached to ONE Gmail message (name, type, size, partId, current attachmentId)
     * without downloading any file content. Used right after the app sends an email, to remember
     * where Gmail keeps the files instead of keeping a second copy in our database.
     */
    public List<GmailFetchedAttachment> listMessageAttachments(
            String messageId, String refreshTokenToUse, String clientIdToUse, String clientSecretToUse) throws Exception {
        Gmail gmail = buildGmailService(
                (refreshTokenToUse != null && !refreshTokenToUse.isBlank()) ? refreshTokenToUse : refreshToken,
                (clientIdToUse != null && !clientIdToUse.isBlank()) ? clientIdToUse : clientId,
                (clientSecretToUse != null && !clientSecretToUse.isBlank()) ? clientSecretToUse : clientSecret);
        Message msg = gmail.users().messages().get("me", messageId).setFormat("full").execute();
        if (msg.getPayload() == null) {
            return new ArrayList<>();
        }
        return extractAttachments(msg.getPayload());
    }

    /** JSON reader used to decode Gmail's attachment response as a stream. */
    private static final JsonFactory JSON_FACTORY = new JsonFactory();
    // Gmail sends URL-safe base64 (- and _). Gmail sometimes sends it WITH "=" padding and sometimes
    // without. Jackson's MODIFIED_FOR_URL variant cannot read "=" at all (withPaddingAllowed() does not
    // change that: the variant has no padding character), which made reading a file fail with
    // "Illegal character '=' in base64 content". So the "=" characters are removed from the raw stream
    // first (see PaddingStrippingInputStream) and the data is always decoded as unpadded base64.
    private static final Base64Variant GMAIL_BASE64 = Base64Variants.MODIFIED_FOR_URL.withPaddingAllowed();

    /**
     * Drops every "=" byte from the stream it wraps. In Gmail's JSON answer {"size":..,"data":".."}
     * a "=" can only be base64 padding at the end of the data, so removing it leaves unpadded
     * base64, which GMAIL_BASE64 reads fine. Streams in small chunks: no extra memory.
     */
    private static final class PaddingStrippingInputStream extends java.io.FilterInputStream {
        PaddingStrippingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b;
            do {
                b = super.read();
            } while (b == '=');
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            while (true) {
                int n = in.read(buf, off, len);
                if (n <= 0) {
                    return n;
                }
                int w = off;
                for (int i = off; i < off + n; i++) {
                    if (buf[i] != '=') {
                        buf[w++] = buf[i];
                    }
                }
                if (w > off) {
                    return w - off;
                }
            }
        }
    }

    /**
     * An attachment that is being read from Gmail. Call writeTo(...) once, then close().
     *
     * Gmail answers an attachment request with JSON {"size":..., "data":"<base64>"}. Reading that
     * into a String and decoding it would hold ~2.3x the file size in memory (a 20 MB PDF = ~46 MB
     * of heap). writeTo() instead decodes the base64 while the JSON is still arriving and pushes the
     * bytes straight into the HTTP response, so memory use stays at a few KB whatever the file size.
     */
    public static final class AttachmentContent implements Closeable {
        private final InputStream jsonStream;  // raw Gmail JSON (null when the data was inline)
        private final byte[] inlineBytes;      // tiny files Gmail sends inline inside the message
        private final String attachmentIdUsed; // the Gmail attachment id that worked (may be refreshed)

        AttachmentContent(InputStream jsonStream, byte[] inlineBytes, String attachmentIdUsed) {
            this.jsonStream = jsonStream;
            this.inlineBytes = inlineBytes;
            this.attachmentIdUsed = attachmentIdUsed;
        }

        /** The Gmail attachment id that actually worked (null for inline data). */
        public String getAttachmentIdUsed() {
            return attachmentIdUsed;
        }

        /** Decodes the file into {@code out}; returns the number of bytes written. */
        public long writeTo(OutputStream out) throws IOException {
            if (inlineBytes != null) {
                out.write(inlineBytes);
                return inlineBytes.length;
            }
            try (JsonParser parser = JSON_FACTORY.createParser(new PaddingStrippingInputStream(jsonStream))) {
                JsonToken token;
                while ((token = parser.nextToken()) != null) {
                    if (token == JsonToken.FIELD_NAME && "data".equals(parser.getCurrentName())) {
                        if (parser.nextToken() == JsonToken.VALUE_STRING) {
                            return parser.readBinaryValue(GMAIL_BASE64, out);
                        }
                    }
                }
            }
            return 0L; // an empty file: Gmail omits "data"
        }

        @Override
        public void close() {
            if (jsonStream != null) {
                try {
                    jsonStream.close();
                } catch (IOException ignored) {
                    // nothing useful to do
                }
            }
        }
    }

    /**
     * Opens one attachment of a Gmail message for streaming (see AttachmentContent).
     *
     * Gmail does not promise that an attachment id stays valid forever, so:
     *   1. try the id we stored (one fast request);
     *   2. if Gmail rejects it (400/404), read the message once, find the same file again by its
     *      partId (or, failing that, its file name + size) and use the fresh id.
     * The id that worked is available from AttachmentContent.getAttachmentIdUsed() so the caller
     * can save it and skip step 2 next time.
     *
     * @throws FileNotFoundException when the message or the file is no longer in the mailbox
     */
    public AttachmentContent openAttachment(
            String messageId, String storedAttachmentId, String partId, String filename, Long size,
            String refreshTokenToUse, String clientIdToUse, String clientSecretToUse) throws Exception {
        Gmail gmail = buildGmailService(
                (refreshTokenToUse != null && !refreshTokenToUse.isBlank()) ? refreshTokenToUse : refreshToken,
                (clientIdToUse != null && !clientIdToUse.isBlank()) ? clientIdToUse : clientId,
                (clientSecretToUse != null && !clientSecretToUse.isBlank()) ? clientSecretToUse : clientSecret);

        if (storedAttachmentId != null && !storedAttachmentId.isBlank()) {
            try {
                InputStream in = gmail.users().messages().attachments()
                        .get("me", messageId, storedAttachmentId).executeAsInputStream();
                return new AttachmentContent(in, null, storedAttachmentId);
            } catch (HttpResponseException e) {
                if (e.getStatusCode() != 400 && e.getStatusCode() != 404) {
                    throw e;
                }
                log.info("Stored Gmail attachment id for message {} no longer works ({}); looking the file up again",
                        messageId, e.getStatusCode());
            }
        }

        Message msg;
        try {
            msg = gmail.users().messages().get("me", messageId).setFormat("full").execute();
        } catch (HttpResponseException e) {
            if (e.getStatusCode() == 404) {
                throw new FileNotFoundException("The email that carried this file is no longer in Gmail");
            }
            throw e;
        }

        MessagePart part = findAttachmentPart(msg.getPayload(), partId, filename, size);
        if (part == null || part.getBody() == null) {
            throw new FileNotFoundException("The file is no longer attached to that email in Gmail");
        }
        MessagePartBody body = part.getBody();
        if (body.getAttachmentId() != null && !body.getAttachmentId().isBlank()) {
            InputStream in = gmail.users().messages().attachments()
                    .get("me", messageId, body.getAttachmentId()).executeAsInputStream();
            return new AttachmentContent(in, null, body.getAttachmentId());
        }
        if (body.getData() != null) {
            // Very small files come inline inside the message instead of as a separate download.
            return new AttachmentContent(null, Base64.getUrlDecoder().decode(body.getData()), null);
        }
        throw new FileNotFoundException("The file has no content in Gmail");
    }

    /**
     * Finds one file inside a message: first by partId (exact), then by file name + size, then by
     * file name alone when that name appears only once.
     */
    private MessagePart findAttachmentPart(MessagePart root, String partId, String filename, Long size) {
        List<MessagePart> files = new ArrayList<>();
        collectFileParts(root, files);
        if (partId != null && !partId.isBlank()) {
            for (MessagePart p : files) {
                if (partId.equals(p.getPartId())) {
                    return p;
                }
            }
        }
        if (filename == null) {
            return null;
        }
        MessagePart onlyByName = null;
        int sameName = 0;
        for (MessagePart p : files) {
            if (filename.equals(p.getFilename())) {
                sameName++;
                onlyByName = p;
                Integer partSize = p.getBody() != null ? p.getBody().getSize() : null;
                if (size != null && partSize != null && size.longValue() == partSize.longValue()) {
                    return p;
                }
            }
        }
        return sameName == 1 ? onlyByName : null;
    }

    private void collectFileParts(MessagePart part, List<MessagePart> out) {
        if (part == null) {
            return;
        }
        if (part.getFilename() != null && !part.getFilename().isEmpty()) {
            out.add(part);
        }
        if (part.getParts() != null) {
            for (MessagePart child : part.getParts()) {
                collectFileParts(child, out);
            }
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    /**
     * Builds and authenticates a Gmail service instance using the single
     * legacy globally-configured GMAIL_REFRESH_TOKEN. Only used by the
     * no-arg fallback overloads above (fetchThreadMessages(threadId),
     * searchThreadIdsBySubject(subject), fetchAttachmentBytes(id, attId))
     * for any not-yet-updated caller — RfiGmailSyncService now always
     * calls the per-user overloads with that RFI's own sender's RFI
     * Settings credentials instead.
     */
    private Gmail buildGmailService() throws Exception {
        return buildGmailService(refreshToken, clientId, clientSecret);
    }

    /**
     * Builds and authenticates a Gmail service instance for a SPECIFIC
     * refresh token + Client ID/Secret — this is what lets
     * sendWithAttachment/sendReplyInThread send as whichever account's
     * token AND own OAuth app credentials they were given, instead of
     * always the one globally-configured application.properties client.
     */
    private Gmail buildGmailService(String refreshTokenToUse, String clientIdToUse, String clientSecretToUse) throws Exception {
        if (refreshTokenToUse == null || refreshTokenToUse.isBlank()) {
            throw new Exception("No Gmail refresh token available to authenticate with");
        }
        if (clientIdToUse == null || clientIdToUse.isBlank()
                || clientSecretToUse == null || clientSecretToUse.isBlank()) {
            throw new Exception("Gmail API OAuth client is not configured — add your Client ID "
                    + "and Client Secret in RFI Settings");
        }
        return clientFor(refreshTokenToUse, clientIdToUse, clientSecretToUse);
    }

    // ── Shared transport + small per-credential client cache ─────────────────────────────────
    //
    // Before: every Gmail operation created TWO new NetHttpTransport objects and called
    // credential.refreshToken() (a round-trip to Google) - about 3 times per "Sync Gmail" click.
    // Now: ONE transport for the whole app, and one Gmail client per (token, client id, secret).
    // GoogleCredential refreshes its own access token when it is missing or about to expire,
    // so no manual refresh is needed. The cache key is a hash of the credentials, so saving a new
    // token/secret in RFI Settings automatically selects a fresh client. At most 16 clients are
    // kept (least recently used is dropped) - a few KB each.

    private static volatile NetHttpTransport sharedTransport;

    private static NetHttpTransport transport() throws Exception {
        NetHttpTransport t = sharedTransport;
        if (t == null) {
            synchronized (GmailEmailService.class) {
                t = sharedTransport;
                if (t == null) {
                    t = GoogleNetHttpTransport.newTrustedTransport();
                    sharedTransport = t;
                }
            }
        }
        return t;
    }

    private static final int MAX_CACHED_CLIENTS = 16;

    private static final Map<String, Gmail> CLIENT_CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Gmail> eldest) {
            return size() > MAX_CACHED_CLIENTS;
        }
    };

    static String clientCacheKey(String token, String id, String secret) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(token.getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(id.getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(secret.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns the cached Gmail client for these credentials, creating it on first use. */
    static Gmail clientFor(String refreshTokenToUse, String clientIdToUse, String clientSecretToUse) throws Exception {
        String key = clientCacheKey(refreshTokenToUse, clientIdToUse, clientSecretToUse);
        synchronized (CLIENT_CACHE) {
            Gmail cached = CLIENT_CACHE.get(key);
            if (cached != null) {
                return cached;
            }
        }
        NetHttpTransport http = transport();
        GoogleCredential credential = new GoogleCredential.Builder()
                .setTransport(http)
                .setJsonFactory(GsonFactory.getDefaultInstance())
                .setClientSecrets(clientIdToUse, clientSecretToUse)
                .build()
                .setRefreshToken(refreshTokenToUse);
        Gmail gmail = new Gmail.Builder(http, GsonFactory.getDefaultInstance(), credential)
                .setApplicationName("RFI Email Service")
                .build();
        synchronized (CLIENT_CACHE) {
            Gmail raced = CLIENT_CACHE.putIfAbsent(key, gmail);
            return raced != null ? raced : gmail;
        }
    }

    /**
     * Parses a Gmail API Message object into our GmailFetchedMessage DTO.
     */
    private GmailFetchedMessage parseGmailMessage(Message msg) {
        GmailFetchedMessage result = new GmailFetchedMessage();
        result.setGmailMessageId(msg.getId());
        result.setGmailThreadId(msg.getThreadId());

        MessagePart payload = msg.getPayload();
        if (payload != null) {
            List<MessagePartHeader> headers = payload.getHeaders();
            List<String> authResults = new java.util.ArrayList<>();
            if (headers != null) {
                for (MessagePartHeader header : headers) {
                    String name = header.getName();
                    String value = header.getValue();
                    if ("Authentication-Results".equalsIgnoreCase(name)) {
                        authResults.add(value);
                    } else if ("From".equalsIgnoreCase(name)) {
                        result.setFromAddress(value);
                    } else if ("To".equalsIgnoreCase(name)) {
                        result.setToAddress(value);
                    } else if ("Cc".equalsIgnoreCase(name)) {
                        result.setCcAddress(value);
                    } else if ("Message-ID".equalsIgnoreCase(name) || "Message-Id".equalsIgnoreCase(name)) {
                        result.setRfcMessageId(value != null ? value.trim() : null);
                    } else if ("Subject".equalsIgnoreCase(name)) {
                        result.setSubject(value);
                    } else if ("In-Reply-To".equalsIgnoreCase(name)) {
                        result.setInReplyTo(value);
                    } else if ("References".equalsIgnoreCase(name)) {
                        result.setReferences(value);
                    }
                }
            }
            result.setAuthenticatedSender(isSenderAuthenticated(authResults, result.getFromAddress()));

            // Extract body
            String bodyText = extractMessageBody(payload);
            result.setBodyText(bodyText);

            // Extract snippet
            String snippet = msg.getSnippet();
            result.setSnippet(snippet != null ? snippet : (bodyText != null ? bodyText.substring(0, Math.min(200, bodyText.length())) : ""));

            // Extract attachments
            result.setAttachments(extractAttachments(payload));
        }

        // Parse the message date from the internalDate (milliseconds since epoch)
        if (msg.getInternalDate() != null) {
            LocalDateTime messageDate = LocalDateTime.ofInstant(
                    Instant.ofEpochMilli(msg.getInternalDate()),
                    ZoneId.systemDefault());
            result.setMessageDate(messageDate);
        }

        return result;
    }

    // ── Sender authentication (anti-forgery) ─────────────────────────────
    private static final Pattern AUTH_DKIM_DOMAIN = Pattern.compile("header\\.(?:i|d)=@?([^\\s;]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern AUTH_SPF_FROM = Pattern.compile("smtp\\.mailfrom=([^\\s;]+)", Pattern.CASE_INSENSITIVE);

    /**
     * Did Gmail verify that this mail really comes from the domain written in its From address?
     * Only the "Authentication-Results" header ADDED BY GMAIL (it starts with "mx.google.com") is
     * trusted - a sender can write any other such header into a forged mail. Accepted: DMARC pass,
     * or DKIM pass / SPF pass for the SAME domain as the From address. (An SPF pass for some other
     * domain proves nothing, because a forger can pass SPF with his own domain.)
     */
    static boolean isSenderAuthenticated(List<String> authResultsHeaders, String fromAddress) {
        String fromDomain = domainOf(fromAddress);
        if (fromDomain == null || authResultsHeaders == null) {
            return false;
        }
        for (String header : authResultsHeaders) {
            if (header == null || !header.trim().toLowerCase().startsWith("mx.google.com")) {
                continue;
            }
            for (String part : header.split(";")) {
                String seg = part.trim().toLowerCase();
                if (seg.startsWith("dmarc=pass")) {
                    return true;
                }
                if (seg.startsWith("dkim=pass")) {
                    java.util.regex.Matcher m = AUTH_DKIM_DOMAIN.matcher(seg);
                    while (m.find()) {
                        if (sameOrchildDomain(fromDomain, domainOf(m.group(1)))) {
                            return true;
                        }
                    }
                } else if (seg.startsWith("spf=pass")) {
                    java.util.regex.Matcher m = AUTH_SPF_FROM.matcher(seg);
                    while (m.find()) {
                        if (sameOrchildDomain(fromDomain, domainOf(m.group(1)))) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** "Name <a@b.com>" / "a@b.com" / "b.com" -> "b.com" (lower case), or null. */
    private static String domainOf(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toLowerCase();
        int lt = v.lastIndexOf('<');
        int gt = v.lastIndexOf('>');
        if (lt >= 0 && gt > lt) {
            v = v.substring(lt + 1, gt).trim();
        }
        int at = v.lastIndexOf('@');
        String d = at >= 0 ? v.substring(at + 1) : v;
        d = d.trim();
        return d.isEmpty() ? null : d;
    }

    private static boolean sameOrchildDomain(String fromDomain, String authDomain) {
        if (fromDomain == null || authDomain == null) {
            return false;
        }
        return fromDomain.equals(authDomain)
                || fromDomain.endsWith("." + authDomain)
                || authDomain.endsWith("." + fromDomain);
    }

    private static final Pattern CHARSET_IN_CONTENT_TYPE = Pattern.compile("charset=\"?([^\";\\s]+)", Pattern.CASE_INSENSITIVE);

    /**
     * Extracts the text body of a Gmail message for storage.
     *  - text/plain is preferred; HTML-only mail is converted to plain text (no raw HTML stored)
     *  - decoded with the part's own charset (UTF-8 if none) - never the server's default charset
     *  - the quoted history is cut off and the result is capped (see EmailBodyCleaner)
     */
    String extractMessageBody(MessagePart part) {
        if (part == null) {
            return "";
        }
        String plain = findBodyOfType(part, "text/plain");
        if (plain != null && !plain.isBlank()) {
            return EmailBodyCleaner.cleanPlain(plain, EmailBodyCleaner.DEFAULT_MAX_CHARS);
        }
        String html = findBodyOfType(part, "text/html");
        if (html != null && !html.isBlank()) {
            return EmailBodyCleaner.cleanHtml(html, EmailBodyCleaner.DEFAULT_MAX_CHARS);
        }
        return "";
    }

    /** First non-empty body of the given MIME type (depth first). Attached text files are not bodies. */
    private String findBodyOfType(MessagePart part, String mimeType) {
        if (part == null) {
            return null;
        }
        boolean isAttachment = part.getFilename() != null && !part.getFilename().isEmpty();
        if (!isAttachment && mimeType.equalsIgnoreCase(part.getMimeType())) {
            MessagePartBody partBody = part.getBody();
            if (partBody != null && partBody.getData() != null) {
                byte[] bytes = Base64.getUrlDecoder().decode(partBody.getData());
                return new String(bytes, charsetOf(part));
            }
        }
        if (part.getParts() != null) {
            for (MessagePart sub : part.getParts()) {
                String found = findBodyOfType(sub, mimeType);
                if (found != null && !found.isBlank()) {
                    return found;
                }
            }
        }
        return null;
    }

    static Charset charsetOf(MessagePart part) {
        if (part.getHeaders() != null) {
            for (MessagePartHeader h : part.getHeaders()) {
                if ("Content-Type".equalsIgnoreCase(h.getName()) && h.getValue() != null) {
                    Matcher m = CHARSET_IN_CONTENT_TYPE.matcher(h.getValue());
                    if (m.find()) {
                        try {
                            return Charset.forName(m.group(1).trim());
                        } catch (Exception ignored) {
                            // unknown charset name -> UTF-8
                        }
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private List<GmailFetchedAttachment> extractAttachments(MessagePart part) {
    List<GmailFetchedAttachment> attachments = new ArrayList<>();

    if (part == null || part.getParts() == null) {
        return attachments;
    }

    for (MessagePart subPart : part.getParts()) {
        // The Gmail API has no explicit "disposition" field on MessagePart —
        // a part is treated as an attachment when it carries a non-empty
        // filename (the same signal Gmail's own UI/clients use).
        String filename = subPart.getFilename();
        if (filename != null && !filename.isEmpty()) {
            GmailFetchedAttachment att = new GmailFetchedAttachment();
            att.setGmailAttachmentId(subPart.getBody() != null ? subPart.getBody().getAttachmentId() : null);
            att.setPartId(subPart.getPartId());
            att.setFilename(subPart.getFilename());
            att.setMimeType(subPart.getMimeType());
            att.setSize(subPart.getBody() != null && subPart.getBody().getSize() != null
                    ? subPart.getBody().getSize().longValue() : 0L);
            attachments.add(att);
        }

        // Recurse — attachments can be nested inside nested multipart parts.
        if (subPart.getParts() != null && !subPart.getParts().isEmpty()) {
            attachments.addAll(extractAttachments(subPart));
        }
    }

    return attachments;
}

    /**
     * Escapes special characters in a Gmail search query.
     */
    private String escapeGmailSearchQuery(String query) {
        if (query == null) {
            return "";
        }
        return query.replace("\"", "\\\"").replace("\\", "\\\\");
    }
}