package com.example.backend.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * An OLD email address that used to belong to an employee.
 *
 * Written by the system only (never by users) when an employee's email changes. It lets the RFI
 * module keep treating a reply that still arrives from the old address as coming from the same
 * person, and it stops anybody else from claiming that old address.
 */
@Entity
@Table(name = "user_email_aliases")
@Data
@NoArgsConstructor
public class UserEmailAlias {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The employee this old address belonged to (users.username). */
    @Column(name = "username", nullable = false, length = 255)
    private String username;

    /** The old address, stored lower-case. Unique: one address can only ever belong to one person. */
    @Column(name = "email", nullable = false, unique = true, length = 254)
    private String email;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}