package com.example.backend.repository;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.example.backend.entity.RfiInboxDismissed;

@Repository
public interface RfiInboxDismissedRepository extends JpaRepository<RfiInboxDismissed, Long> {

    /** Of the given Gmail message ids, the ones this user already removed. ONE query per page. */
    @Query("select d.gmailMessageId from RfiInboxDismissed d where d.userId = :userId and d.gmailMessageId in :ids")
    List<String> findDismissedAmong(@Param("userId") Long userId, @Param("ids") Collection<String> ids);
}