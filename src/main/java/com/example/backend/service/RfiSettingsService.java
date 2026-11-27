package com.example.backend.service;

import com.example.backend.dto.RfiSettingsDto;
import com.example.backend.dto.EmailContactDto;
import com.example.backend.entity.RfiSettings;
import com.example.backend.entity.RfiEmailAddressType;
import com.example.backend.entity.User;
import org.springframework.transaction.annotation.Propagation;
import com.example.backend.repository.RfiSettingsRepository;
import com.example.backend.repository.UserRepository;
import com.example.backend.Exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

/**
 * RfiSettingsService.java
 * =====================================================================
 * MERGED Service combining the functionality of both:
 * - RfiSettingsService (token, Gmail config)
 * - RfiEmailContactService (TO/CC email addresses, favorites)
 * 
 * All operations now occur on a single RfiSettings entity, minimizing
 * database rows and improving transaction efficiency. Email contacts
 * are stored as JSON within RfiSettings, not in a separate table.
 * =====================================================================
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class RfiSettingsService {
    
    @Autowired 
    private  RfiSettingsRepository rfiSettingsRepository;
    @Autowired 
    private  UserRepository userRepository;

    // AES-256-GCM, key from the KYC_ENCRYPTION_KEY environment variable (same service the KYC
    // module already uses). New values are stored as  "v2:" + base64(iv + ciphertext + tag).
    @Autowired
    private EncryptionService encryptionService;

    /** Marks a value encrypted with EncryptionService (AES-GCM). Anything without it is LEGACY. */
    static final String V2_PREFIX = "v2:";

    // LEGACY ONLY: the old hardcoded key (AES/ECB). Kept so values saved before this fix can still
    // be read once and re-encrypted by RfiSecretMigrationRunner. The key was committed to the
    // repository, so treat every legacy ciphertext as compromised: after the migration has run,
    // rotate the Google OAuth client secret + refresh token, then delete this field and the
    // legacy methods below.
    // SECURITY: no key is written in the code any more. Supply it ONLY while old values still need
    // migrating, through the RFI_LEGACY_ENCRYPTION_KEY environment variable, then remove it.
    @Value("${rfi.legacy-encryption-key:}")
    private String legacyKey = "";
    private static final String LEGACY_ALGORITHM = "AES";
    
    // One shared definition of a valid email (see RfiAccessService#VALID_EMAIL).
    private static final Pattern EMAIL_PATTERN = RfiAccessService.VALID_EMAIL;
    
    // ==================== Fast credential reads ====================
    //
    // Every send / sync / inbox call / automatic reply check needs the same five values (Gmail address,
    // Client ID, Client Secret, refresh token, "token valid"). They used to be read with FIVE separate
    // queries, each loading the WHOLE settings row (including the contact lists), i.e. five network
    // round-trips to Railway before Gmail was even contacted. Now ONE query reads just those columns,
    // and the result is kept for a few seconds. It is dropped as soon as the settings change
    // (saveSettings / clearToken / markTokenAsInvalid), so a reconnect or an invalid token applies at once.
    // Only the still-ENCRYPTED values are kept, a few hundred bytes per user.

    private static final long CREDENTIAL_CACHE_MS = 20_000L;
    private static final int CREDENTIAL_CACHE_MAX = 200;

    private record CredentialSnapshot(String gmailEmail, String clientId, String encryptedSecret,
                                      String encryptedToken, Boolean tokenValidFlag, LocalDateTime tokenExpiry) {
        /** Same rule as RfiSettings#isTokenValid. */
        boolean usable() {
            if (tokenValidFlag == null || !tokenValidFlag) {
                return false;
            }
            return tokenExpiry == null || !LocalDateTime.now().isAfter(tokenExpiry);
        }
    }

    private record CachedCredentials(long expiresAtMs, CredentialSnapshot value) { }

    private final ConcurrentHashMap<Long, CachedCredentials> credentialCache = new ConcurrentHashMap<>();

    /** Same errors as getRfiSettingsOrThrow: 401 without a user id, 404-style when the user has no settings row. */
    private CredentialSnapshot credentialsOf(Long userId) {
        if (userId == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not authenticated");
        }
        long now = System.currentTimeMillis();
        CachedCredentials hit = credentialCache.get(userId);
        if (hit != null && hit.expiresAtMs() > now) {
            return hit.value();
        }
        RfiSettingsRepository.CredentialRow row = rfiSettingsRepository.findCredentialRowByUserId(userId)
            .orElseThrow(() -> new ResourceNotFoundException("RFI settings not found for user: " + userId));
        CredentialSnapshot snapshot = new CredentialSnapshot(
            row.getGmailEmail(), row.getGmailClientId(), row.getGmailClientSecret(),
            row.getGmailRefreshToken(), row.getTokenValid(), row.getTokenExpiryDate());
        if (credentialCache.size() >= CREDENTIAL_CACHE_MAX) {
            credentialCache.clear();
        }
        credentialCache.put(userId, new CachedCredentials(now + CREDENTIAL_CACHE_MS, snapshot));
        return snapshot;
    }

    /** Forget the remembered credentials now AND again after the surrounding transaction commits. */
    private void evictCredentials(Long userId) {
        if (userId == null) {
            return;
        }
        credentialCache.remove(userId);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    credentialCache.remove(userId);
                }
            });
        }
    }

    // ==================== Settings Management ====================
    
    /**
     * Get RFI settings for a user
     */
    @Transactional(readOnly = true)
    public RfiSettingsDto getSettingsByUserId(Long userId) {
        RfiSettings settings = getRfiSettingsOrThrow(userId);
        return mapToDto(settings);
    }
    
    /**
     * Save or update RFI settings (Gmail config only)
     */
    @Transactional
    public RfiSettingsDto saveSettings(Long userId, RfiSettingsDto settingsDto) {
        log.info("Saving RFI settings for user: {}", userId);
        
        // Get or create settings
        RfiSettings settings = rfiSettingsRepository.findByUserId(userId)
            .orElseGet(() -> {
                RfiSettings newSettings = new RfiSettings();
                User user = userRepository.findById(userId)
                    .orElseThrow(() -> new ResourceNotFoundException("User not found: " + userId));
                newSettings.setUser(user);
                return newSettings;
            });
        
        // Update Gmail fields
        settings.setGmailEmail(settingsDto.getGmailEmail());
        settings.setGmailClientId(settingsDto.getGmailClientId());
        
        // Only update Client Secret if provided (not null/blank)
        if (settingsDto.getGmailClientSecret() != null && !settingsDto.getGmailClientSecret().isBlank()) {
            settings.setGmailClientSecret(encryptToken(settingsDto.getGmailClientSecret()));
        }
        
        // Only update refresh token if provided
        if (settingsDto.getGmailRefreshToken() != null && !settingsDto.getGmailRefreshToken().isBlank()) {
            String encryptedToken = encryptToken(settingsDto.getGmailRefreshToken());
            settings.setGmailRefreshToken(encryptedToken);
            settings.setTokenValid(true);
            settings.setTokenExpiryDate(LocalDateTime.now().plusMonths(6));
        }
        
        RfiSettings saved = rfiSettingsRepository.save(settings);
        evictCredentials(userId);
        log.info("RFI settings saved successfully for user: {}", userId);
        
        return mapToDto(saved);
    }
    
    /**
     * Validate if the refresh token is still valid
     */
    public boolean validateToken(String encryptedToken, String gmailEmail) {
        try {
            if (encryptedToken == null || encryptedToken.isEmpty()) {
                return false;
            }
            
            if (gmailEmail == null || gmailEmail.isEmpty()) {
                return false;
            }
            
            // Try to decrypt to verify token format
            String decryptedToken = decryptToken(encryptedToken);
            
            // Token should be long enough for OAuth refresh token
            return decryptedToken != null && !decryptedToken.isEmpty() && decryptedToken.length() > 10;
            
        } catch (Exception e) {
            log.error("Token validation failed", e);
            return false;
        }
    }
    
    /**
     * Clear the stored token for a user
     */
    @Transactional
    public void clearToken(Long userId) {
        log.info("Clearing token for user: {}", userId);
        
        RfiSettings settings = getRfiSettingsOrThrow(userId);
        
        settings.setGmailRefreshToken(null);
        settings.setTokenValid(false);
        
        rfiSettingsRepository.save(settings);
        evictCredentials(userId);
        log.info("Token cleared for user: {}", userId);
    }
    
    /**
     * Get decrypted token for use in sending emails
     */
    public String getDecryptedToken(Long userId) {
        CredentialSnapshot c = credentialsOf(userId);
        
        if (c.encryptedToken() == null) {
            throw new RuntimeException("No refresh token configured for user");
        }
        
        if (!Boolean.TRUE.equals(c.tokenValidFlag())) {
            throw new RuntimeException("Token is invalid or expired");
        }
        
        return decryptToken(c.encryptedToken());
    }
    
    /**
     * Get Gmail email for a user
     */
    public String getGmailEmail(Long userId) {
        return credentialsOf(userId).gmailEmail();
    }

    /**
     * Get the user's own OAuth Client ID (not secret, stored as plain text)
     */
    public String getGmailClientId(Long userId) {
        return credentialsOf(userId).clientId();
    }

    /**
     * Get the user's own decrypted OAuth Client Secret
     */
    public String getDecryptedClientSecret(Long userId) {
        CredentialSnapshot c = credentialsOf(userId);

        if (c.encryptedSecret() == null) {
            throw new RuntimeException("No Gmail Client Secret configured for user");
        }

        return decryptToken(c.encryptedSecret());
    }
    
    /**
     * Mark token as invalid (when API returns invalid_grant error)
     */
    @Transactional
    public void markTokenAsInvalid(Long userId) {
        RfiSettings settings = getRfiSettingsOrThrow(userId);
        settings.setTokenValid(false);
        rfiSettingsRepository.save(settings);
        evictCredentials(userId);
        log.warn("Token marked as invalid for user: {}", userId);
    }

    /**
     * Check if user has valid RFI settings configured
     */
    public boolean hasValidSettings(Long userId) {
        try {
            if (userId == null) {
                return false;
            }
            CredentialSnapshot c = credentialsOf(userId); // throws (-> false below) when there is no settings row
            return c.gmailEmail() != null &&
                   c.clientId() != null && !c.clientId().isBlank() &&
                   c.encryptedSecret() != null &&
                   c.encryptedToken() != null && 
                   c.usable();
        } catch (Exception e) {
            return false;
        }
    }
    
    // ==================== Email Contact Management (Merged) ====================
    
    /**
     * Get all TO contacts (favorited or not), sorted A-Z
     */
    @Transactional(readOnly = true)
    private List<EmailContactDto> getAllToContacts(Long userId) {
        RfiSettings settings = getOrCreateRfiSettings(userId);
        return settings.getAllToContacts().stream()
            .map(contact -> EmailContactDto.fromEntity(contact, RfiEmailAddressType.TO))
            .collect(Collectors.toList());
    }
    
    /**
     * Get only favorited TO contacts
     */
    @Transactional(readOnly = true)
    private List<EmailContactDto> getFavoriteToContacts(Long userId) {
        RfiSettings settings = getOrCreateRfiSettings(userId);
        return settings.getFavoriteToContacts().stream()
            .map(contact -> EmailContactDto.fromEntity(contact, RfiEmailAddressType.TO))
            .collect(Collectors.toList());
    }
    
    /**
     * Get all CC contacts (favorited or not), sorted A-Z
     */
    @Transactional(readOnly = true)
    private List<EmailContactDto> getAllCcContacts(Long userId) {
        RfiSettings settings = getOrCreateRfiSettings(userId);
        return settings.getAllCcContacts().stream()
            .map(contact -> EmailContactDto.fromEntity(contact, RfiEmailAddressType.CC))
            .collect(Collectors.toList());
    }
    
    /**
     * Get only favorited CC contacts
     */
    @Transactional(readOnly = true)
    private List<EmailContactDto> getFavoriteCcContacts(Long userId) {
        RfiSettings settings = getOrCreateRfiSettings(userId);
        return settings.getFavoriteCcContacts().stream()
            .map(contact -> EmailContactDto.fromEntity(contact, RfiEmailAddressType.CC))
            .collect(Collectors.toList());
    }
    
    /**
     * Get all contacts of a specific type
     */
    @Transactional(readOnly = true)
    public List<EmailContactDto> getAllContacts(Long userId, RfiEmailAddressType type) {
        if (type == RfiEmailAddressType.TO) {
            return getAllToContacts(userId);
        } else {
            return getAllCcContacts(userId);
        }
    }
    
    /**
     * Get only favorited contacts of a specific type
     */
    @Transactional(readOnly = true)
    public List<EmailContactDto> getFavoriteContacts(Long userId, RfiEmailAddressType type) {
        if (type == RfiEmailAddressType.TO) {
            return getFavoriteToContacts(userId);
        } else {
            return getFavoriteCcContacts(userId);
        }
    }
    
    /**
     * Record that an email was used as a TO recipient
     * This updates lastUsedAt and ensures the contact exists
     * Silently fails for invalid emails (they would've failed upstream)
     */
    @Transactional
    public void recordToContactUsage(Long userId, String email) {
        try {
            String normalized = normalizeEmail(email);
            if (!isValidEmail(normalized)) {
                return; // Silently ignore invalid emails
            }
            
            RfiSettings settings = rfiSettingsRepository.findByUserId(userId)
                .orElse(null);
            if (settings == null) {
                return; // Silently ignore if settings don't exist yet
            }
            
            settings.recordToContactUsage(normalized);
            rfiSettingsRepository.save(settings);
            log.debug("Recorded TO contact usage for user: {}", userId);
        } catch (Exception e) {
            log.debug("Failed to record TO contact usage", e);
        }
    }
    
    /**
     * Record that an email was used as a CC recipient
     */
    @Transactional
    public void recordCcContactUsage(Long userId, String email) {
        try {
            String normalized = normalizeEmail(email);
            if (!isValidEmail(normalized)) {
                return; // Silently ignore invalid emails
            }
            
            RfiSettings settings = rfiSettingsRepository.findByUserId(userId)
                .orElse(null);
            if (settings == null) {
                return; // Silently ignore if settings don't exist yet
            }
            
            settings.recordCcContactUsage(normalized);
            rfiSettingsRepository.save(settings);
            log.debug("Recorded CC contact usage for user: {}", userId);
        } catch (Exception e) {
            log.debug("Failed to record CC contact usage", e);
        }
    }
    
    /**
     * Record email usage for a specific type
     */
        @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordContactUsage(Long userId, RfiEmailAddressType type, String email) {
        if (type == RfiEmailAddressType.TO) {
            recordToContactUsage(userId, email);
        } else {
            recordCcContactUsage(userId, email);
        }
    }
    
    /**
     * Set favorite status for a TO contact
     */
    @Transactional
    private List<EmailContactDto> setToContactFavorite(Long userId, String email, boolean favorite) {
        String normalized = normalizeEmail(email);
        validateEmail(normalized);
        
        RfiSettings settings = getOrCreateRfiSettings(userId);
        settings.setToContactFavorite(normalized, favorite);
        rfiSettingsRepository.save(settings);
        
        log.info("Set TO contact favorite for user: {}, favorite: {}", userId, favorite);
        return getAllToContacts(userId);
    }
    
    /**
     * Set favorite status for a CC contact
     */
    @Transactional
    private List<EmailContactDto> setCcContactFavorite(Long userId, String email, boolean favorite) {
        String normalized = normalizeEmail(email);
        validateEmail(normalized);
        
        RfiSettings settings = getOrCreateRfiSettings(userId);
        settings.setCcContactFavorite(normalized, favorite);
        rfiSettingsRepository.save(settings);
        
        log.info("Set CC contact favorite for user: {}, favorite: {}", userId, favorite);
        return getAllCcContacts(userId);
    }
    
    /**
     * Set favorite status for contact of specific type
     */
    @Transactional
    public List<EmailContactDto> setContactFavorite(Long userId, RfiEmailAddressType type, String email, boolean favorite) {
        if (type == RfiEmailAddressType.TO) {
            return setToContactFavorite(userId, email, favorite);
        } else {
            return setCcContactFavorite(userId, email, favorite);
        }
    }
    
    /**
     * Delete a TO contact
     */
    @Transactional
    private List<EmailContactDto> deleteToContact(Long userId, String email) {
        String normalized = normalizeEmail(email);
        validateEmail(normalized);
        
        RfiSettings settings = getOrCreateRfiSettings(userId);
        settings.removeToContact(normalized);
        rfiSettingsRepository.save(settings);
        
        log.info("Deleted TO contact for user: {}", userId);
        return getAllToContacts(userId);
    }
    
    /**
     * Delete a CC contact
     */
    @Transactional
    private List<EmailContactDto> deleteCcContact(Long userId, String email) {
        String normalized = normalizeEmail(email);
        validateEmail(normalized);
        
        RfiSettings settings = getOrCreateRfiSettings(userId);
        settings.removeCcContact(normalized);
        rfiSettingsRepository.save(settings);
        
        log.info("Deleted CC contact for user: {}", userId);
        return getAllCcContacts(userId);
    }
    
    /**
     * Delete contact of specific type
     */
    @Transactional
    public List<EmailContactDto> deleteContact(Long userId, RfiEmailAddressType type, String email) {
        if (type == RfiEmailAddressType.TO) {
            return deleteToContact(userId, email);
        } else {
            return deleteCcContact(userId, email);
        }
    }
    
    // ==================== Encryption Methods ====================
    
    /** New values: AES-256-GCM through EncryptionService, tagged "v2:". */
    private String encryptToken(String token) {
        try {
            return V2_PREFIX + encryptionService.encryptText(token);
        } catch (Exception e) {
            log.error("Encryption failed", e);
            throw new RuntimeException("Failed to encrypt token");
        }
    }

    /** Reads both formats: "v2:..." (GCM) and old values without the prefix (legacy ECB). */
    private String decryptToken(String encryptedToken) {
        try {
            if (isV2(encryptedToken)) {
                return encryptionService.decryptText(encryptedToken.substring(V2_PREFIX.length()));
            }
            return decryptLegacy(encryptedToken);
        } catch (Exception e) {
            // Never put the exception text in the message: it can contain parts of the value.
            log.error("Decryption failed ({})", e.getClass().getSimpleName());
            throw new RuntimeException("Failed to decrypt token");
        }
    }

    static boolean isV2(String value) {
        return value != null && value.startsWith(V2_PREFIX);
    }

    private String decryptLegacy(String encryptedToken) throws Exception {
        if (legacyKey == null || legacyKey.isBlank()) {
            throw new IllegalStateException("No legacy encryption key is configured");
        }
        byte[] keyBytes = legacyKey.getBytes(StandardCharsets.UTF_8);
        SecretKeySpec key = new SecretKeySpec(keyBytes, 0, keyBytes.length, LEGACY_ALGORITHM);
        Cipher cipher = Cipher.getInstance(LEGACY_ALGORITHM);
        cipher.init(Cipher.DECRYPT_MODE, key);
        byte[] decrypted = cipher.doFinal(Base64.getDecoder().decode(encryptedToken));
        return new String(decrypted, StandardCharsets.UTF_8);
    }

    /**
     * One-time (idempotent) migration: re-encrypts every legacy secret/token with AES-GCM.
     * Rows already on "v2:" are left alone. A row that cannot be decrypted is skipped and logged
     * (the user simply has to reconnect Gmail) - it never stops the application from starting.
     *
     * @return how many values were re-encrypted
     */
    @Transactional
    public int reencryptLegacySecrets() {
        int changed = 0;
        for (RfiSettings s : rfiSettingsRepository.findAll()) {
            boolean dirty = false;
            String secret = s.getGmailClientSecret();
            if (secret != null && !secret.isBlank() && !isV2(secret)) {
                try {
                    s.setGmailClientSecret(encryptToken(decryptLegacy(secret)));
                    dirty = true;
                    changed++;
                } catch (Exception e) {
                    log.warn("RFI settings {}: client secret could not be migrated (reconnect needed)", s.getId());
                }
            }
            String token = s.getGmailRefreshToken();
            if (token != null && !token.isBlank() && !isV2(token)) {
                try {
                    s.setGmailRefreshToken(encryptToken(decryptLegacy(token)));
                    dirty = true;
                    changed++;
                } catch (Exception e) {
                    log.warn("RFI settings {}: refresh token could not be migrated (reconnect needed)", s.getId());
                }
            }
            if (dirty) {
                rfiSettingsRepository.save(s);
            }
        }
        if (changed > 0) {
            log.info("Re-encrypted {} RFI Gmail secret value(s) with AES-GCM", changed);
        }
        return changed;
    }
    
    // ==================== Validation & Helper Methods ====================
    
    private String normalizeEmail(String email) {
        return email.trim().toLowerCase();
    }
    
    private boolean isValidEmail(String email) {
        return email != null && !email.isEmpty() && EMAIL_PATTERN.matcher(email).matches();
    }
    
    private void validateEmail(String email) {
        if (email == null || email.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Email address is required");
        }
        if (!isValidEmail(email)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "\"" + email + "\" is not a valid email address");
        }
    }
    
    private RfiSettings getRfiSettingsOrThrow(Long userId) {
        if (userId == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not authenticated");
        }
        return rfiSettingsRepository.findByUserId(userId)
            .orElseThrow(() -> new ResourceNotFoundException("RFI settings not found for user: " + userId));
    }

    /**
     * Get the user's RfiSettings row, creating an empty one if it doesn't
     * exist yet. Email contacts (TO/CC) must work even for a user who has
     * never configured Gmail, so contact read/write methods use this
     * instead of getRfiSettingsOrThrow, which would otherwise 400 on every
     * /contacts/** call until the user first saves Gmail settings.
     */
    @Transactional
    private RfiSettings getOrCreateRfiSettings(Long userId) {
        if (userId == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not authenticated");
        }
        return rfiSettingsRepository.findByUserId(userId)
            .orElseGet(() -> {
                User user = userRepository.findById(userId)
                    .orElseThrow(() -> new ResourceNotFoundException("User not found: " + userId));
                RfiSettings newSettings = new RfiSettings();
                newSettings.setUser(user);
                // gmail_email is NOT NULL in the schema; default to empty
                // string until the user actually configures Gmail via
                // POST /api/rfi-settings.
                newSettings.setGmailEmail("");
                return rfiSettingsRepository.save(newSettings);
            });
    }
    
    // ==================== Mapping Methods ====================
    
    private RfiSettingsDto mapToDto(RfiSettings settings) {
        return RfiSettingsDto.builder()
            .id(settings.getId())
            .gmailEmail(settings.getGmailEmail())
            .gmailClientId(settings.getGmailClientId())
            // SECURITY: never send secrets (not even encrypted) to the browser. The UI only needs
            // tokenValid to show the connection status.
            .gmailClientSecret(null)
            .gmailRefreshToken(null)
            .tokenValid(settings.getTokenValid())
            .tokenExpiryDate(settings.getTokenExpiryDate())
            .toContacts(settings.getAllToContacts().stream()
                .map(c -> EmailContactDto.fromEntity(c, RfiEmailAddressType.TO))
                .collect(Collectors.toList()))
            .ccContacts(settings.getAllCcContacts().stream()
                .map(c -> EmailContactDto.fromEntity(c, RfiEmailAddressType.CC))
                .collect(Collectors.toList()))
            .build();
    }
}