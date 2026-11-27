package com.example.backend.dto;

import java.util.ArrayList;
import java.util.List;

import com.example.backend.entity.Rfi;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Result of linking chosen inbox emails to an RFI. */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RfiLinkEmailsResultDto {

    private int requested;
    private int linked;
    /** One entry per message that was NOT linked, with a short reason. */
    private List<Skipped> skipped = new ArrayList<>();
    /** The RFI after linking (status / response date may have changed). */
    private Rfi updatedRfi;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Skipped {
        private String messageId;
        private String reason;
    }
}