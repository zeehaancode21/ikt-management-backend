package com.example.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One result of the cross-project "Search RFIs" (Body switch on): which RFI, in which project.
 * Deliberately tiny (no email text) so a search across every project stays light on memory.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RfiBodySearchHitDto {
    private Long id;
    private String projectName;
    private String rfiNumber;
    private String subject;
    private String status;
}