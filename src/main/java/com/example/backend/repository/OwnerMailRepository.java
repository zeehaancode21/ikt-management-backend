package com.example.backend.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import com.example.backend.entity.OwnerMail;

/** NEW FILE. Every query is scoped to the owner who sent the mail. */
public interface OwnerMailRepository extends JpaRepository<OwnerMail, Long> {

    /** History list: only the small columns (the big body is NOT loaded here). */
    interface HistoryRow {
        Long getId();
        String getSubject();
        String getAudience();
        int getTotalCount();
        int getSentCount();
        int getFailedCount();
        LocalDateTime getCreatedAt();
    }

    Page<HistoryRow> findBySentByOrderByCreatedAtDesc(String sentBy, Pageable pageable);

    Optional<OwnerMail> findByIdAndSentBy(Long id, String sentBy);

    List<OwnerMail> findBySentByAndIdIn(String sentBy, List<Long> ids);

    @Query("SELECT m.id FROM OwnerMail m WHERE m.sentBy = :sentBy AND m.createdAt < :before")
    List<Long> findIdsOlderThan(@Param("sentBy") String sentBy, @Param("before") LocalDateTime before);

    /** Returns rows removed. One statement, no entity loading. */
    @Transactional
    @Modifying
    @Query("DELETE FROM OwnerMail m WHERE m.sentBy = :sentBy AND m.id IN :ids")
    int deleteByIds(@Param("sentBy") String sentBy, @Param("ids") List<Long> ids);
}