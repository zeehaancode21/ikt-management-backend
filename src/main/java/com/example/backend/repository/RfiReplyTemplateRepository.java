package com.example.backend.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.backend.entity.RfiReplyTemplate;

/** Private reply snippets: always looked up by the owner's username, so nobody can read or change another user's. */
@Repository
public interface RfiReplyTemplateRepository extends JpaRepository<RfiReplyTemplate, Long> {

    List<RfiReplyTemplate> findByUsernameOrderByTitleAsc(String username);

    Optional<RfiReplyTemplate> findByIdAndUsername(Long id, String username);

    long countByUsername(String username);

    boolean existsByUsernameAndTitleIgnoreCase(String username, String title);

    boolean existsByUsernameAndTitleIgnoreCaseAndIdNot(String username, String title, Long id);
}