package com.example.backend.dto;

/**
 * Body of POST /api/rfi-share-links/project-links.
 *
 * Creates the "Project + RFIs" client link (the same kind of link the Projects page makes) from the RFI
 * screen. Give the project by id, or by name when only the name is known (e.g. from a single RFI).
 *
 * @param projectId     the project's id (preferred)
 * @param projectName   used only when projectId is null
 * @param expiresInDays null = never expires, otherwise 1..3650
 */
public record RfiProjectLinkCreateRequest(
        Long projectId,
        String projectName,
        Integer expiresInDays) {
}