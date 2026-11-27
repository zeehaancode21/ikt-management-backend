package com.example.backend.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import com.example.backend.entity.RfiFavoriteProject;

/** RfiFavoriteProjectRepository.java (NEW FILE) */
public interface RfiFavoriteProjectRepository extends JpaRepository<RfiFavoriteProject, Long> {

    Optional<RfiFavoriteProject> findByUsername(String username);

    @Transactional
    void deleteByUsername(String username);
}