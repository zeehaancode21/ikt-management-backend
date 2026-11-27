package com.example.backend.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.backend.entity.RfiCcGroup;

/** Private CC groups: always looked up by the owner's username, so nobody can read or change another user's. */
@Repository
public interface RfiCcGroupRepository extends JpaRepository<RfiCcGroup, Long> {

    List<RfiCcGroup> findByUsernameAndProjectNameOrderByNameAsc(String username, String projectName);

    List<RfiCcGroup> findByUsernameOrderByProjectNameAscNameAsc(String username);

    Optional<RfiCcGroup> findByIdAndUsername(Long id, String username);

    long countByUsernameAndProjectName(String username, String projectName);

    boolean existsByUsernameAndProjectNameAndNameIgnoreCase(String username, String projectName, String name);
}