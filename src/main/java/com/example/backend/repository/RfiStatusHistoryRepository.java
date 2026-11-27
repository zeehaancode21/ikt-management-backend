package com.example.backend.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.example.backend.entity.RfiActionSource;
import com.example.backend.entity.RfiStatusHistory;

/**
 * Repository for RfiStatusHistory entities.
 * Tracks all status changes on RFIs for audit and timeline purposes.
 */
@Repository
public interface RfiStatusHistoryRepository extends JpaRepository<RfiStatusHistory, Long> {

    /**
     * Fetches all status history for an RFI, ordered by timestamp (oldest first).
     */
    List<RfiStatusHistory> findByRfiIdOrderByChangedAtAsc(Long rfiId);

    /** The newest status change a PERSON made in the app (used so an older email cannot undo it). */
    Optional<RfiStatusHistory> findFirstByRfiIdAndSourceOrderByChangedAtDesc(Long rfiId, RfiActionSource source);

    /** One row per RFI: when its status last changed. */
    interface LastActivityRow {
        Long getRfiId();
        LocalDateTime getLastAt();
    }

    /**
     * Newest status change of each of the given RFIs - ONE grouped query for a whole list
     * (backs the "recently updated" order of the dashboard's "My RFIs" section).
     */
    @Query("SELECT h.rfi.id AS rfiId, MAX(h.changedAt) AS lastAt FROM RfiStatusHistory h "
         + "WHERE h.rfi.id IN :rfiIds GROUP BY h.rfi.id")
    List<LastActivityRow> findLastChangeByRfiIds(@Param("rfiIds") Collection<Long> rfiIds);
}