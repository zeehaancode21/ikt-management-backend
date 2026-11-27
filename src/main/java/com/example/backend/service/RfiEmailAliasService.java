package com.example.backend.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.backend.entity.Rfi;
import com.example.backend.entity.User;
import com.example.backend.entity.UserEmailAlias;
import com.example.backend.repository.RfiRepository;
import com.example.backend.repository.UserEmailAliasRepository;
import com.example.backend.repository.UserRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * Keeps RFIs attached to a person when their email address changes, and guards who may use an address.
 *
 * RFIs store people's addresses as plain text (To / CC / sender). When an employee changes email:
 *   1. the old address is remembered as an alias of that employee (system-written only);
 *   2. every RFI that carried the old address now carries the new one;
 *   3. a reply that still arrives from the old address is resolved to the same person.
 * Messages already in the timeline are never rewritten - they show what really happened.
 */
@Service
@Slf4j
public class RfiEmailAliasService {

    @Autowired
    private UserEmailAliasRepository aliasRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RfiRepository rfiRepository;

    /** Tiny 30 s cache: role checks on a long RFI list would otherwise ask the database once per RFI. */
    private static final long CACHE_MS = 30_000L;
    private record Cached(long expiresAtMs, String current) { }
    private final ConcurrentHashMap<String, Cached> aliasCache = new ConcurrentHashMap<>();

    private static String norm(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    /** Exact-address matcher: "an@x.com" must not match inside "joan@x.com" or "an@x.com.au". */
    private static Pattern addressPattern(String address) {
        return Pattern.compile("(?<![A-Za-z0-9._%+'\\-])" + Pattern.quote(address)
                + "(?![A-Za-z0-9\\-])(?!\\.[A-Za-z0-9])", Pattern.CASE_INSENSITIVE);
    }

    private static boolean containsAddress(String list, Pattern pattern) {
        return list != null && !list.isBlank() && pattern.matcher(list).find();
    }

    /**
     * SECURITY (S1): may {@code username} take {@code wantedEmail} as their address?
     * Not allowed when the address is another employee's current address, an old address (alias) of
     * another employee, or an address that already sits on an RFI (a client or someone else's address).
     * Returns null when allowed, otherwise a message for the user.
     */
    @Transactional(readOnly = true)
    public String whyEmailNotAllowed(String username, String wantedEmail) {
        String wanted = norm(wantedEmail);
        if (wanted.isEmpty()) {
            return null;
        }
        Optional<User> self = userRepository.findByUsername(username);
        if (self.isPresent() && wanted.equals(norm(self.get().getEmail()))) {
            return null; // not a change
        }

        Optional<User> holder = userRepository.findFirstByEmailIgnoreCase(wanted);
        if (holder.isPresent() && !sameUser(holder.get().getUsername(), username)) {
            return "This email address is already used by another employee";
        }

        Optional<UserEmailAlias> alias = aliasRepository.findByEmail(wanted);
        if (alias.isPresent() && !sameUser(alias.get().getUsername(), username)) {
            return "This email address used to belong to another employee";
        }

        // Already on an RFI as To / CC / sender -> it belongs to a client or someone else. Own old
        // addresses are fine (they are aliases of this same user, handled above).
        boolean ownAlias = alias.isPresent() && sameUser(alias.get().getUsername(), username);
        if (!ownAlias && isOnAnyRfi(wanted)) {
            return "This email address is already used on RFIs by someone else (for example a client)";
        }
        return null;
    }

    private static boolean sameUser(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    private boolean isOnAnyRfi(String address) {
        Pattern pattern = addressPattern(address);
        for (RfiRepository.AddressRow row : rfiRepository.findAddressRowsMentioning("%" + address + "%")) {
            if (containsAddress(row.getRecipientEmail(), pattern)
                    || containsAddress(row.getCcEmails(), pattern)
                    || containsAddress(row.getSenderEmail(), pattern)) {
                return true;
            }
        }
        return false;
    }

    /**
     * R4: call right after an employee's email changed from {@code oldEmail} to {@code newEmail}.
     * Runs in the caller's transaction, so the email change and the RFI re-linking succeed or fail together.
     */
    @Transactional
    public int applyEmailChange(String username, String oldEmail, String newEmail) {
        String oldNorm = norm(oldEmail);
        String newNorm = norm(newEmail);
        if (oldNorm.isEmpty() || newNorm.isEmpty() || oldNorm.equals(newNorm)) {
            return 0;
        }

        aliasCache.clear();
        if (aliasRepository.findByEmail(oldNorm).isEmpty()) {
            UserEmailAlias alias = new UserEmailAlias();
            alias.setUsername(username);
            alias.setEmail(oldNorm);
            aliasRepository.save(alias);
        }
        // Going back to an old address: it is a real address again, not an alias.
        aliasRepository.findByEmail(newNorm).ifPresent(aliasRepository::delete);

        Pattern oldPattern = addressPattern(oldNorm);
        String replacement = Matcher.quoteReplacement(newEmail.trim());
        List<Rfi> changed = new ArrayList<>();
        for (Rfi rfi : rfiRepository.findMentioningEmail("%" + oldNorm + "%")) {
            boolean touched = false;
            if (containsAddress(rfi.getRecipientEmail(), oldPattern)) {
                rfi.setRecipientEmail(oldPattern.matcher(rfi.getRecipientEmail()).replaceAll(replacement));
                touched = true;
            }
            if (containsAddress(rfi.getCcEmails(), oldPattern)) {
                rfi.setCcEmails(oldPattern.matcher(rfi.getCcEmails()).replaceAll(replacement));
                touched = true;
            }
            if (containsAddress(rfi.getSenderEmail(), oldPattern)) {
                rfi.setSenderEmail(oldPattern.matcher(rfi.getSenderEmail()).replaceAll(replacement));
                touched = true;
            }
            if (touched) {
                changed.add(rfi);
            }
        }
        if (!changed.isEmpty()) {
            rfiRepository.saveAll(changed);
        }
        log.info("Email change for '{}': {} RFI(s) re-linked from the old address to the new one", username, changed.size());
        return changed.size();
    }

    /**
     * If {@code email} is an OLD address of an employee, the employee's CURRENT address; otherwise
     * empty. Used so a reply from the old address still counts as that person.
     *
     * PERFORMANCE: deliberately NOT @Transactional. This is called for EVERY RFI of a list (twice, see
     * RfiAccessService#annotateFor) and almost always answered from the in-memory cache. With the
     * annotation each call still opened and committed a database transaction (several network round-trips
     * to Railway) even on a cache hit - a 100-RFI list paid for ~200 of them. The two lookups below are
     * single-row reads that need no transaction (when a caller already has one, they simply join it).
     */
    public Optional<String> currentEmailForAlias(String email) {
        String e = norm(email);
        if (e.isEmpty()) {
            return Optional.empty();
        }
        long now = System.currentTimeMillis();
        Cached cached = aliasCache.get(e);
        if (cached != null && cached.expiresAtMs() > now) {
            return Optional.ofNullable(cached.current());
        }
        String current = aliasRepository.findByEmail(e)
                .flatMap(a -> userRepository.findByUsername(a.getUsername()))
                .map(User::getEmail)
                .filter(cur -> cur != null && !cur.isBlank())
                .orElse(null);
        if (aliasCache.size() > 5000) {
            aliasCache.clear();
        }
        aliasCache.put(e, new Cached(now + CACHE_MS, current));
        return Optional.ofNullable(current);
    }

    /**
     * The employee an address belongs to - current address first, then old (alias) addresses.
     * No @Transactional for the same reason as above (plain single-row reads; joins a caller's transaction if any).
     */
    public Optional<User> findUserByAnyEmail(String email) {
        String e = norm(email);
        if (e.isEmpty()) {
            return Optional.empty();
        }
        Optional<User> direct = userRepository.findFirstByEmailIgnoreCase(e);
        if (direct.isPresent()) {
            return direct;
        }
        return aliasRepository.findByEmail(e).flatMap(a -> userRepository.findByUsername(a.getUsername()));
    }
}