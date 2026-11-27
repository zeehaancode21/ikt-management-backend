package com.example.backend.dto;

import lombok.Data;
import lombok.NoArgsConstructor;

/** A saved reply snippet as sent to / received from the browser. */
@Data
@NoArgsConstructor
public class RfiReplyTemplateDto {
    private Long id;
    private String title;
    private String body;
}