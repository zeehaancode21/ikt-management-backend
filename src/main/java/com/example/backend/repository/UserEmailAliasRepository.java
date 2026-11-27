package com.example.backend.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.backend.entity.UserEmailAlias;

@Repository
public interface UserEmailAliasRepository extends JpaRepository<UserEmailAlias, Long> {

    /** Addresses are stored lower-case, so callers pass a lower-cased address. */
    Optional<UserEmailAlias> findByEmail(String email);
}