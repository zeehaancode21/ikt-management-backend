package com.example.backend.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.server.ResponseStatusException;

import com.example.backend.Exception.ResourceNotFoundException;
import com.example.backend.entity.Rfi;
import com.example.backend.entity.RfiInternalStage;
import com.example.backend.entity.RfiParticipantRole;
import com.example.backend.repository.RfiRepository;
import com.example.backend.repository.UserRepository;

/**
 * THE one place that answers: "may this person act on this RFI?"
 *
 * Rule: a user may change status / reply / resubmit ONLY if their email is in the
 * RFI's To list or CC list, OR they are the person who sent the RFI (SENDER),
 * OR they are an OWNER and the RFI is waiting for the Owner (see below).
 * Everybody else is VIEWER = read-only.
 *
 * OWNER BYPASS: once the Checker has approved an internal RFI it sits with the Owner
 * (stage DRAFT_OWNER). The Owner is neither on To/CC (that is the Checker) nor the sender
 * (that is the Drafter), yet must ALWAYS be able to edit it, cancel it and send it to the
 * client. So while an RFI is in DRAFT_OWNER, every user who is "an Owner of it" bypasses the
 * To/CC rule. "An Owner of it" = the Owner the RFI was assigned to, OR any user whose account
 * role is OWNER. (Without the second part, an RFI auto-assigned to one Owner account could not
 * be sent by any other Owner account: they got 403 / read-only.)
 *
 * The To and CC lists are already stored on the RFI itself
 * (Rfi.recipientEmail = To, Rfi.ccEmails = CC), so nothing extra has to be
 * stored or migrated: every existing RFI works immediately.
 *
 * Fails CLOSED: unknown user, user with no email, or a blank email = VIEWER.
 */
@Service
public class RfiAccessService {

    // Finds every email address inside a text, even when it is written like
    // "Doe, John <john@x.com>" (a plain split on commas would break that).
    private static final Pattern EMAIL_FINDER =
            Pattern.compile("[A-Za-z0-9._%+'\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");

    /**
     * THE one definition of "a valid single email address" for the whole RFI module. It allows the
     * same characters as EMAIL_FINDER above, so an address that is accepted here is always found
     * by parseEmails (and therefore always works in the To/CC permission checks), and anything
     * with spaces, commas, brackets or a second "@" is refused.
     */
    public static final Pattern VALID_EMAIL =
            Pattern.compile("^[A-Za-z0-9._%+'\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$");

    public static boolean isValidEmail(String email) {
        return email != null && VALID_EMAIL.matcher(email).matches();
    }

    /** Account role of an Owner (the same value RfiServiceImpl#resolveOwner checks). */
    private static final String OWNER_ROLE = "OWNER";

    @Autowired
    private RfiRepository rfiRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RfiEmailAliasService emailAliasService;

    // ── Email helpers ────────────────────────────────────────────────────

    /** "Name <A@B.com>" or " A@B.com " -> "a@b.com". Returns null when no email is found. */
    public static String normalizeEmail(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher m = EMAIL_FINDER.matcher(raw);
        return m.find() ? m.group().toLowerCase() : null;
    }

    /** Every email address found in a comma/semicolon separated list, lower-cased, no duplicates. */
    public static Set<String> parseEmails(String list) {
        Set<String> result = new LinkedHashSet<>();
        if (list == null || list.isBlank()) {
            return result;
        }
        Matcher m = EMAIL_FINDER.matcher(list);
        while (m.find()) {
            result.add(m.group().toLowerCase());
        }
        return result;
    }

    public Set<String> toEmails(Rfi rfi) {
        return parseEmails(rfi.getRecipientEmail());
    }

    public Set<String> ccEmails(Rfi rfi) {
        return parseEmails(rfi.getCcEmails());
    }

    /** To + CC together (used to notify everyone who is "in the loop"). */
    public List<String> participantEmails(Rfi rfi) {
        Set<String> all = new LinkedHashSet<>(toEmails(rfi));
        all.addAll(ccEmails(rfi));
        return new ArrayList<>(all);
    }

    // ── Role lookup ──────────────────────────────────────────────────────

    /**
     * Role of an email address on this RFI. If the address is in BOTH lists,
     * TO wins (the person was addressed directly).
     */
    public RfiParticipantRole roleOfEmail(Rfi rfi, String email) {
        String normalized = normalizeEmail(email);
        if (normalized == null) {
            return RfiParticipantRole.VIEWER;
        }
        if (toEmails(rfi).contains(normalized)) {
            return RfiParticipantRole.TO;
        }
        if (ccEmails(rfi).contains(normalized)) {
            return RfiParticipantRole.CC;
        }
        // An employee who changed email: a mail still coming from their OLD address is the same person.
        // (Their RFIs were already moved to the new address, so look the new address up once.)
        String current = emailAliasService.currentEmailForAlias(normalized)
                .map(RfiAccessService::normalizeEmail).orElse(null);
        if (current != null && !current.equals(normalized)) {
            if (toEmails(rfi).contains(current)) {
                return RfiParticipantRole.TO;
            }
            if (ccEmails(rfi).contains(current)) {
                return RfiParticipantRole.CC;
            }
        }
        return RfiParticipantRole.VIEWER;
    }

    /**
     * Role of a logged-in user (looked up by username -> their account email).
     * TO / CC win; otherwise the user who sent the RFI is SENDER.
     */
    public RfiParticipantRole roleOfUser(Rfi rfi, String username) {
        return resolveRole(rfi, username, viewerOf(username));
    }

    /**
     * The ONE place a user's role on an RFI is worked out (roleOfUser and annotate both use it, so
     * what the screen shows and what the server enforces can never disagree).
     *
     * TO / CC win. Otherwise the person who sent it is SENDER, and so is an OWNER of an approved
     * iRFI that is waiting for the Owner: that Owner is neither the sender (that is the Drafter) nor
     * on To/CC (that is the Checker), yet must be able to edit, cancel and send it to the client.
     * Without this the Owner got 403 from RfiAccessInterceptor on /draft, /dispatch and /status.
     */
    private RfiParticipantRole resolveRole(Rfi rfi, String username, Viewer viewer) {
        RfiParticipantRole role = roleOfEmail(rfi, viewer.email);
        if (role == RfiParticipantRole.VIEWER
                && (isSender(rfi, username, viewer.email) || isOwnerAwaitingSend(rfi, username, viewer.hasOwnerRole))) {
            return RfiParticipantRole.SENDER;
        }
        return role;
    }

    /**
     * True when this RFI is waiting for its Owner (stage DRAFT_OWNER) and this user is an Owner of
     * it. This is the Owner bypass: it overrides the To/CC rule. Once the RFI has been sent the Owner
     * is its sentBy, so the normal sender rule takes over from there.
     */
    private static boolean isOwnerAwaitingSend(Rfi rfi, String username, boolean hasOwnerRole) {
        return rfi != null
                && rfi.getInternalStage() == RfiInternalStage.DRAFT_OWNER
                && isOwnerOf(rfi, username, hasOwnerRole);
    }

    /** The Owner the RFI is assigned to (ignores case and blanks). */
    private static boolean isAssignedOwner(Rfi rfi, String username) {
        return username != null
                && rfi.getOwnerUsername() != null
                && rfi.getOwnerUsername().trim().equalsIgnoreCase(username.trim());
    }

    /** Assigned Owner, or any user whose account role is OWNER. */
    private static boolean isOwnerOf(Rfi rfi, String username, boolean hasOwnerRole) {
        return hasOwnerRole || isAssignedOwner(rfi, username);
    }

    /**
     * Public form of the Owner rule, for RfiServiceImpl (edit draft / send to client): is this user
     * an Owner of this RFI? It only answers WHO; the caller still checks the RFI is in the right
     * stage. Fails closed: unknown user = false.
     */
    public boolean isOwnerOf(Rfi rfi, String username) {
        if (rfi == null || username == null || username.isBlank()) {
            return false;
        }
        return isAssignedOwner(rfi, username) || viewerOf(username).hasOwnerRole;
    }

    /** True when this user created/sent the RFI (by username, or by the sender email on the RFI). */
    private boolean isSender(Rfi rfi, String username, String userEmail) {
        if (username != null && rfi.getSentBy() != null
                && rfi.getSentBy().trim().equalsIgnoreCase(username.trim())) {
            return true;
        }
        String normalizedUserEmail = normalizeEmail(userEmail);
        String senderEmail = normalizeEmail(rfi.getSenderEmail());
        return normalizedUserEmail != null && normalizedUserEmail.equals(senderEmail);
    }

    /** The account email of a username, or null if the user/email doesn't exist. */
    public String emailOfUser(String username) {
        return viewerOf(username).email;
    }

    /** What we need to know about the logged-in user, read from the database in ONE query. */
    private static final class Viewer {
        final String email;
        final boolean hasOwnerRole;
        /** The owner switched this person to RFI "View only" (Admin Console -> Access Control). Owners never are. */
        final boolean viewOnly;

        Viewer(String email, boolean hasOwnerRole) {
            this(email, hasOwnerRole, false);
        }

        Viewer(String email, boolean hasOwnerRole, boolean viewOnly) {
            this.email = email;
            this.hasOwnerRole = hasOwnerRole;
            this.viewOnly = viewOnly;
        }
    }

    /** Prefix of the request attribute that remembers a looked-up Viewer for the rest of ONE HTTP request. */
    private static final String VIEWER_ATTR = "rfi.viewer.";

    /**
     * Email + OWNER-role flag of a username. Unknown / blank user = no email, no owner role (fails closed).
     *
     * PERFORMANCE: one HTTP request used to read the same user row several times (the access interceptor,
     * the service check, then annotate). The answer is now remembered for the rest of THAT request only
     * (request attribute), so access changes still take effect on the very next request. Threads without a
     * request (scheduler, parallel sync workers) always read the database.
     */
    private Viewer viewerOf(String username) {
        if (username == null || username.isBlank()) {
            return new Viewer(null, false);
        }
        final String key = username.trim();
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        if (request != null) {
            try {
                Object remembered = request.getAttribute(VIEWER_ATTR + key, RequestAttributes.SCOPE_REQUEST);
                if (remembered instanceof Viewer v) {
                    return v;
                }
            } catch (IllegalStateException requestNoLongerActive) {
                request = null; // fall through to a plain database read
            }
        }
        Viewer loaded = loadViewer(key);
        if (request != null) {
            try {
                request.setAttribute(VIEWER_ATTR + key, loaded, RequestAttributes.SCOPE_REQUEST);
            } catch (IllegalStateException requestNoLongerActive) {
                // not remembered - harmless
            }
        }
        return loaded;
    }

    private Viewer loadViewer(String username) {
        return userRepository.findByUsername(username)
                .map(u -> {
                    boolean owner = OWNER_ROLE.equalsIgnoreCase(u.getRole() == null ? null : u.getRole().trim());
                    boolean viewOnly = !owner
                            && Boolean.TRUE.equals(u.getRfiAccess())
                            && Boolean.TRUE.equals(u.getRfiViewOnly());
                    return new Viewer(u.getEmail(), owner, viewOnly);
                })
                .orElse(new Viewer(null, false));
    }

    // ── Who may be put on To / CC ────────────────────────────────────────

    /**
     * Blocks (400) an RFI whose To or CC list names an employee who does not have FULL RFI access.
     * An employee the owner set to "No access" or "View only" (Admin Console -> Access Control) can
     * never act on an RFI, so they must not be addressed on one. The error names each person and
     * their access level. Owners and people without an account (clients, consultants) always pass.
     *
     * @param to the To address(es) (one address or a comma/semicolon list)
     * @param cc the CC address(es)
     */
    public void requireFullRfiAccessForRecipients(String to, Iterable<String> cc) {
        List<String> problems = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        checkRecipients("To", parseEmails(to), seen, problems);
        if (cc != null) {
            Set<String> ccEmails = new LinkedHashSet<>();
            for (String c : cc) {
                ccEmails.addAll(parseEmails(c));
            }
            checkRecipients("CC", ccEmails, seen, problems);
        }
        if (!problems.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    String.join(" ", problems)
                            + " Only employees with Full access to RFI can be added to To or CC. "
                            + "Remove them, or ask the owner to give them Full RFI access.");
        }
    }

    private void checkRecipients(String field, Set<String> emails, Set<String> seen, List<String> problems) {
        for (String email : emails) {
            if (!seen.add(email)) {
                continue; // already reported (same address in To and CC)
            }
            emailAliasService.findUserByAnyEmail(email).ifPresent(u -> {
                boolean owner = OWNER_ROLE.equalsIgnoreCase(u.getRole() == null ? null : u.getRole().trim());
                if (owner) {
                    return;
                }
                String level;
                if (!Boolean.TRUE.equals(u.getRfiAccess())) {
                    level = "No access";
                } else if (Boolean.TRUE.equals(u.getRfiViewOnly())) {
                    level = "View only";
                } else {
                    return; // Full access
                }
                problems.add(u.getUsername() + " (" + email + ") cannot be added in " + field
                        + ": their RFI access is \"" + level + "\".");
            });
        }
    }

    // ── Enforcement ──────────────────────────────────────────────────────

    /** Blocks (403) anyone who is not on the To/CC list and did not send the RFI. Returns the role of an allowed user. */
    public RfiParticipantRole requireParticipant(Rfi rfi, String username) {
        Viewer viewer = viewerOf(username);
        // View-only people (owner's Access Control switch) can never change an RFI, even if they are
        // on its To/CC list or sent it. Second line of defence behind RfiModuleAccessInterceptor.
        if (viewer.viewOnly) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You have view-only access to RFIs. You can read them but not change anything. Ask the owner for full access.");
        }
        RfiParticipantRole role = resolveRole(rfi, username, viewer);
        if (!role.canModify()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You are not the sender, the Owner or on the To or CC list of this RFI, so you can only view it. "
                            + "Changing the status, replying and resubmitting are not allowed.");
        }
        return role;
    }

    /**
     * Blocks (404) a request whose URL names one project but whose RFI id belongs to another.
     * The screens always send the RFI's own project, so this changes nothing for normal use; it
     * only stops a hand-made URL from mixing a project name with a foreign RFI id.
     */
    public void requireRfiBelongsToProject(Long rfiId, String projectName) {
        // PERFORMANCE: reads ONLY the project name column. This used to load the whole RFI (email body,
        // attachment join) just to compare one string, and the controller then loaded it again.
        String actualName = rfiRepository.findProjectNameById(rfiId)
                .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));
        assertSameProject(actualName, projectName);
    }

    /** Same 404 rule as {@link #requireRfiBelongsToProject}, for an RFI the caller has ALREADY loaded (no extra query). */
    public void requireRfiInProject(Rfi rfi, String projectName) {
        assertSameProject(rfi == null ? null : rfi.getProjectName(), projectName);
    }

    private static void assertSameProject(String actualName, String askedName) {
        String actual = actualName == null ? "" : actualName.trim();
        String asked = askedName == null ? "" : askedName.trim();
        if (!actual.equalsIgnoreCase(asked)) {
            throw new ResourceNotFoundException("RFI not found in project: " + askedName);
        }
    }

    /**
     * Project check + participant check with ONE read of the RFI (the write-route interceptor used to read it
     * twice: once for the project, once for the role). Same errors in the same order: 404 unknown RFI,
     * 404 wrong project, then 403 / view-only from {@link #requireParticipant(Rfi, String)}.
     */
    public RfiParticipantRole requireParticipantInProject(Long rfiId, String username, String projectName) {
        Rfi rfi = rfiRepository.findById(rfiId)
                .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));
        assertSameProject(rfi.getProjectName(), projectName);
        return requireParticipant(rfi, username);
    }

    /** True when the owner switched this user to RFI "View only" (owners never are). */
    public boolean isViewOnly(String username) {
        return viewerOf(username).viewOnly;
    }

    /** Same as above but loads the RFI first. */
    public RfiParticipantRole requireParticipant(Long rfiId, String username) {
        Rfi rfi = rfiRepository.findById(rfiId)
                .orElseThrow(() -> new ResourceNotFoundException("RFI not found with ID: " + rfiId));
        return requireParticipant(rfi, username);
    }

    // ── Marking an RFI for the person who is looking at it ───────────────

    /** Fills in participantRole + canModify (not saved to the database). */
    public Rfi annotate(Rfi rfi, String username) {
        if (rfi == null) {
            return null;
        }
        return annotateFor(rfi, username, viewerOf(username));
    }

    /** Same, for many RFIs, but looks the user up only once. */
    public List<Rfi> annotate(List<Rfi> rfis, String username) {
        if (rfis == null) {
            return null;
        }
        Viewer viewer = viewerOf(username);
        for (Rfi rfi : rfis) {
            annotateFor(rfi, username, viewer);
        }
        return rfis;
    }

    private Rfi annotateFor(Rfi rfi, String username, Viewer viewer) {
        if (viewer.viewOnly) {
            // View-only: nothing is changeable and no internal-workflow action is offered.
            rfi.setParticipantRole(RfiParticipantRole.VIEWER);
            rfi.setCanModify(false);
            rfi.setReceivedByViewer(isRecipientNotSender(rfi, username, viewer.email));
            rfi.setInternalRole(null);
            return rfi;
        }
        RfiParticipantRole role = resolveRole(rfi, username, viewer);
        rfi.setParticipantRole(role);
        rfi.setCanModify(role.canModify());
        rfi.setReceivedByViewer(isRecipientNotSender(rfi, username, viewer.email));
        rfi.setInternalRole(internalRoleOf(rfi, username, viewer.hasOwnerRole));
        return rfi;
    }

    /**
     * The user's part in the internal workflow on this RFI, or null.
     *   older generated draft (sourceRfiId set)   -> OWNER is the person it is assigned to
     *                                                (or any OWNER-role user while it waits for the Owner)
     *   waiting for the Owner (DRAFT_OWNER)       -> OWNER: the assigned Owner or any OWNER-role user
     *   already sent (DISPATCHED)                 -> OWNER: the Owner it is assigned to / who sent it
     *   otherwise                                 -> CHECKER, DRAFTER (the creator)
     */
    public String internalRoleOf(Rfi rfi, String username) {
        if (rfi == null || username == null || rfi.getInternalStage() == null) {
            return null;
        }
        return internalRoleOf(rfi, username, viewerOf(username).hasOwnerRole);
    }

    private String internalRoleOf(Rfi rfi, String username, boolean hasOwnerRole) {
        if (rfi == null || username == null || rfi.getInternalStage() == null) {
            return null;
        }
        String me = username.trim();
        boolean assignedOwner = isAssignedOwner(rfi, username);
        RfiInternalStage stage = rfi.getInternalStage();
        if (rfi.getSourceRfiId() != null) {
            return (assignedOwner || (stage == RfiInternalStage.DRAFT_OWNER && hasOwnerRole)) ? "OWNER" : null;
        }
        if (stage == RfiInternalStage.DRAFT_OWNER && (assignedOwner || hasOwnerRole)) {
            return "OWNER";
        }
        if (assignedOwner && stage == RfiInternalStage.DISPATCHED) {
            return "OWNER";
        }
        if (rfi.getCheckerUsername() != null && me.equalsIgnoreCase(rfi.getCheckerUsername().trim())) {
            return "CHECKER";
        }
        if ((rfi.getSentBy() != null && me.equalsIgnoreCase(rfi.getSentBy().trim()))
                || (rfi.getDraftedBy() != null && me.equalsIgnoreCase(rfi.getDraftedBy().trim()))) {
            return "DRAFTER";
        }
        return null;
    }

    /**
     * True when this user RECEIVED the RFI: their email is on the To or CC list
     * and they are not the person who sent it. Used to show "RFI Received"
     * instead of "RFI Sent" to an employee who is sent an INTERNAL RFI.
     * (If someone sends an RFI to themselves they are still the sender.)
     */
    public boolean isReceivedBy(Rfi rfi, String username) {
        return isRecipientNotSender(rfi, username, emailOfUser(username));
    }

    private boolean isRecipientNotSender(Rfi rfi, String username, String email) {
        RfiParticipantRole listRole = roleOfEmail(rfi, email);
        boolean onToOrCc = listRole == RfiParticipantRole.TO || listRole == RfiParticipantRole.CC;
        return onToOrCc && !isSender(rfi, username, email);
    }
}