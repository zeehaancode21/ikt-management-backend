package com.example.backend.repository;

import java.time.LocalDateTime;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.example.backend.entity.RfiSettings;

/**
 * RfiSettingsRepository.java
 * =====================================================================
 * Updated repository for the merged RfiSettings table. Email contacts
 * are now part of this entity, stored as JSON columns.
 * 
 * The old RfiEmailContactRepository is no longer needed since all
 * operations are now handled through RfiSettings.
 * =====================================================================
 */
@Repository
public interface RfiSettingsRepository extends JpaRepository<RfiSettings, Long> {
    
    /**
     * Find settings by user ID
     * This is the primary lookup method
     */
    Optional<RfiSettings> findByUserId(Long userId);
    

    /** The six columns every Gmail call needs - NOT the contact / project-address JSON of the same row. */
    interface CredentialRow {
        String getGmailEmail();
        String getGmailClientId();
        String getGmailClientSecret();
        String getGmailRefreshToken();
        Boolean getTokenValid();
        LocalDateTime getTokenExpiryDate();
    }

    @Query("select s.gmailEmail as gmailEmail, s.gmailClientId as gmailClientId, "
         + "s.gmailClientSecret as gmailClientSecret, s.gmailRefreshToken as gmailRefreshToken, "
         + "s.tokenValid as tokenValid, s.tokenExpiryDate as tokenExpiryDate "
         + "from RfiSettings s where s.user.id = :userId")
    Optional<CredentialRow> findCredentialRowByUserId(@Param("userId") Long userId);

    /**
     * Per-project addresses (JSON text) of one user. ONE column only, so the OAuth secret / token
     * columns of the settings row are never loaded just to read addresses.
     */
    @Query("select s.projectContactsJson from RfiSettings s where s.user.id = :userId")
    Optional<String> findProjectContactsJsonByUserId(@Param("userId") Long userId);

    /** Writes only that one column. Returns 0 when the user has no settings row yet. */
    @Modifying
    @Query("update RfiSettings s set s.projectContactsJson = :json where s.user.id = :userId")
    int updateProjectContactsJson(@Param("userId") Long userId, @Param("json") String json);
}