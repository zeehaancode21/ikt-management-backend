package com.example.backend.dto;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The CLIENT EMAIL addresses saved for ONE project (RFI Settings -> Project Addresses). Shared by everybody
 * who has RFI access.
 *
 * It is ONE plain list of addresses - there is no Send To / CC split here. The Create RFI form offers the
 * same list as the "Project" tab (next to Favorites) in BOTH the Send To picker and the CC picker; which
 * field an address ends up in is decided when the RFI is written, not when the address is saved.
 *
 * JSON the app uses:
 *   response : { projectName, emails[], updatedBy }            (+ the legacy mirrors below)
 *   request  : { projectName, emails[] }
 *
 * Backward compatibility (so a browser tab that still runs the previous version of the app keeps working):
 *   - request : if "emails" is missing, "to" and "cc" are merged into one list.
 *   - response: "to" is a copy of "emails" and "cc" is always empty. New code should ignore both.
 */
@Data
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RfiProjectContactsDto {

    private String projectName;

    /** The client's email addresses (lower-case, A-Z, no duplicates in responses). */
    private List<String> emails;

    /** LEGACY. Request: merged into "emails" when "emails" is absent. Response: copy of "emails". */
    private List<String> to;

    /** LEGACY. Request: merged into "emails" when "emails" is absent. Response: always empty. */
    private List<String> cc;

    /** Who saved it last (read-only: ignored on save). */
    private String updatedBy;

    /** Builds a response (fills the legacy mirrors too). */
    public static RfiProjectContactsDto of(String projectName, List<String> emails, String updatedBy) {
        RfiProjectContactsDto dto = new RfiProjectContactsDto();
        dto.projectName = projectName;
        dto.emails = new ArrayList<>(emails);
        dto.to = new ArrayList<>(emails);
        dto.cc = new ArrayList<>();
        dto.updatedBy = updatedBy;
        return dto;
    }
}