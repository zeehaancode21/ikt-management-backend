package com.example.backend.dto;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One custom CC group (RFI Settings -> Email Address -> CC Groups).
 *   response : { id, projectName, name, emails[], autoSelect, color }
 *   request  : { projectName, name, emails[], autoSelect, color }   (id comes from the URL on update)
 */
@Data
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RfiCcGroupDto {

    private Long id;
    private String projectName;
    private String name;
    private List<String> emails = new ArrayList<>();
    private Boolean autoSelect;
    private String color;
}