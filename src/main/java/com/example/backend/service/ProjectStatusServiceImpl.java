package com.example.backend.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.backend.Exception.ResourceNotFoundException;
import com.example.backend.dto.ClientYearOption;
import com.example.backend.dto.ProjectYearOption;
import com.example.backend.entity.ProjectStatus;
import com.example.backend.repository.ProjectStatusRepository;

@Service
@Transactional
public class ProjectStatusServiceImpl implements ProjectStatusService {

    private static final Logger log = LoggerFactory.getLogger(ProjectStatusServiceImpl.class);

    @Autowired
    private ProjectStatusRepository projectStatusRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // Tells the public client RFI pages that a project's RFIs changed (used after a rename).
    @Autowired
    private PublicRfiShareService publicRfiShareService;

    @Override
    public List<String> getAllClients(){
      return projectStatusRepository.getAllClients();
    }

    @Override
    public List<ClientYearOption> getAllClientsGroupedByYear(){
      return projectStatusRepository.getAllClientsGroupedByYear();
    }

    @Override
    public List<String> getProjectsByClients(String client){
        return projectStatusRepository.getProjectsByClients(client);
    }

    @Override
    public List<ProjectYearOption> getProjectsByClientGroupedByYear(String client){
        return projectStatusRepository.getProjectsByClientGroupedByYear(client);
    }
    
    @Override
    public List<ProjectStatus> getAllProjectStatus() {
        return projectStatusRepository.findAll();
    }
    
    @Override
    public ProjectStatus getProjectStatusByJobNumber(String jobNumber) {
        return projectStatusRepository.findByJobNumber(jobNumber)
            .orElseThrow(() -> new ResourceNotFoundException("Project status not found with job number: " + jobNumber));
    }
    
    @Override
    public ProjectStatus createProjectStatus(ProjectStatus projectStatus) {
       if (projectStatusRepository.existsByJobNumber(projectStatus.getJobNumber()) && !projectStatus.getJobNumber().isEmpty()) {
            throw new RuntimeException("Project status with job number " + projectStatus.getJobNumber() + " already exists");
        }
        normalizeTextFields(projectStatus);
        projectStatus.setCreatedAt(LocalDateTime.now());
        projectStatus.setUpdatedAt(LocalDateTime.now());
        return projectStatusRepository.save(projectStatus);
    }

    /**
     * Trims leading/trailing whitespace (and collapses internal double-spaces)
     * on the free-text fields that are used to identify a project — client and
     * projectName in particular. Without this, saving "Project A" and
     * "Project A " (trailing space) are treated as two different projects
     * everywhere they're compared with plain string equality (e.g. the
     * DISTINCT project-name dropdown query), even though they're clearly the
     * same project to a human.
     */
    private void normalizeTextFields(ProjectStatus projectStatus) {
        if (projectStatus.getClient() != null)
            projectStatus.setClient(collapseSpaces(projectStatus.getClient()));
        if (projectStatus.getProjectName() != null)
            projectStatus.setProjectName(collapseSpaces(projectStatus.getProjectName()));
        if (projectStatus.getProjectManager() != null)
            projectStatus.setProjectManager(collapseSpaces(projectStatus.getProjectManager()));
        if (projectStatus.getTeam() != null)
            projectStatus.setTeam(collapseSpaces(projectStatus.getTeam()));
    }

    /** Trims the string and collapses any run of internal whitespace down to a single space. */
    private String collapseSpaces(String value) {
        return value.trim().replaceAll("\\s+", " ");
    }

    // CREATE multiple project status (bulk insert)
    public List<ProjectStatus> createMultipleProjectStatus(List<ProjectStatus> projectStatusList) {
        List<ProjectStatus> savedProjects = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        
        for (int i = 0; i < projectStatusList.size(); i++) {
            ProjectStatus projectStatus = projectStatusList.get(i);
            try {
                if (projectStatusRepository.existsByJobNumber(projectStatus.getJobNumber()) && projectStatus.getJobNumber() != null && !projectStatus.getJobNumber().isEmpty() ) {
                    errors.add("Row " + (i + 1) + ": Job number " + projectStatus.getJobNumber() + " already exists");
                    continue;
                }
                normalizeTextFields(projectStatus);
                projectStatus.setCreatedAt(LocalDateTime.now());
                projectStatus.setUpdatedAt(LocalDateTime.now());
                savedProjects.add(projectStatusRepository.save(projectStatus));
            } catch (Exception e) {
                errors.add("Row " + (i + 1) + ": " + e.getMessage());
            }
        }
        
        if (!errors.isEmpty() && savedProjects.isEmpty()) {
            throw new RuntimeException("Failed to create projects: " + String.join(", ", errors));
        }
        
        return savedProjects;
    }
    
    // CREATE multiple project status (save all at once - faster)
    public List<ProjectStatus> createMultipleProjectStatusBulk(List<ProjectStatus> projectStatusList) {
        java.util.Set<String> seenInThisBatch = new java.util.HashSet<>();

        for (ProjectStatus projectStatus : projectStatusList) {
            String jobNumber = projectStatus.getJobNumber();
            boolean hasJobNumber = jobNumber != null && !jobNumber.isEmpty();

            if (hasJobNumber && projectStatusRepository.existsByJobNumber(jobNumber)) {
                throw new RuntimeException("Project status with job number " + jobNumber + " already exists");
            }
            if (hasJobNumber && !seenInThisBatch.add(jobNumber)) {
                throw new RuntimeException("Duplicate job number " + jobNumber + " within the uploaded batch");
            }

            normalizeTextFields(projectStatus);
            projectStatus.setCreatedAt(LocalDateTime.now());
            projectStatus.setUpdatedAt(LocalDateTime.now());
        }

        return projectStatusRepository.saveAll(projectStatusList);
    }

    /**
     * Updates a project status record. If the project name (or client)
     * changes here, the rename is cascaded to every other table that stores
     * the project name as denormalized plain text: the project master table,
     * work_report, change_orders and documents — so historical records keep
     * pointing at the right project instead of the stale old name.
     */
    @Override
    public ProjectStatus updateProjectStatus(Long projectStatusId, ProjectStatus projectStatusDetails) {
        
        ProjectStatus existingProject = projectStatusRepository.findProjectStatusById(projectStatusId)
        .orElseThrow(() -> new ResourceNotFoundException("Project status not found with id: " + projectStatusId));

        String oldClient = existingProject.getClient();
        String oldProjectName = existingProject.getProjectName();

        // Normalize the incoming payload FIRST so a stray leading/trailing
        // space typed into the name field never turns into a "new" project.
        // Without this, "Project A" and "Project A " compare as different
        // strings everywhere downstream (dropdowns, cascade matching, etc.)
        // even though a human would call them the same project.
        normalizeTextFields(projectStatusDetails);

        log.info(">>> updateProjectStatus() id={} | oldClient='{}' oldProjectName='{}' | incoming client='{}' incoming projectName='{}'",
                projectStatusId, oldClient, oldProjectName,
                projectStatusDetails.getClient(), projectStatusDetails.getProjectName());

        // Update only non-null fields
        if (projectStatusDetails.getClient() != null) 
            existingProject.setClient(projectStatusDetails.getClient());
        if (projectStatusDetails.getProjectName() != null) 
            existingProject.setProjectName(projectStatusDetails.getProjectName());
        if (projectStatusDetails.getApprovalStatus() != null) 
            existingProject.setApprovalStatus(projectStatusDetails.getApprovalStatus());
        if (projectStatusDetails.getFabStatus() != null) 
            existingProject.setFabStatus(projectStatusDetails.getFabStatus());
        if (projectStatusDetails.getRemarks() != null) 
            existingProject.setRemarks(projectStatusDetails.getRemarks());
        if (projectStatusDetails.getProjectManager() != null) 
            existingProject.setProjectManager(projectStatusDetails.getProjectManager());
        if (projectStatusDetails.getJobNumber() != null) 
            existingProject.setJobNumber(projectStatusDetails.getJobNumber());
        if (projectStatusDetails.getTeam() != null) 
            existingProject.setTeam(projectStatusDetails.getTeam());
        if (projectStatusDetails.getIfcDate() != null) 
            existingProject.setIfcDate(projectStatusDetails.getIfcDate());
        if (projectStatusDetails.getIfaDate() != null) 
            existingProject.setIfaDate(projectStatusDetails.getIfaDate());
        if (projectStatusDetails.getYear() != null)
            existingProject.setYear(projectStatusDetails.getYear());
        
        existingProject.setUpdatedAt(LocalDateTime.now());
        ProjectStatus saved = projectStatusRepository.save(existingProject);

        String newClient = saved.getClient();
        String newProjectName = saved.getProjectName();

        log.info(">>> Saved project status. newClient='{}' newProjectName='{}'", newClient, newProjectName);

        cascadeRename(oldClient, oldProjectName, newClient, newProjectName);

        return saved;
    }
    
    @Override
    public void deleteProjectStatus(Long id) {
        ProjectStatus projectStatus = projectStatusRepository.findProjectStatusById(id)
            .orElseThrow(() -> new ResourceNotFoundException("Project status not found with id: " + id));

        // B10: RFIs, their numbers and the client share links are tied to the project NAME. Deleting the project
        // while RFIs still exist would leave them behind (still listed under "All projects" / "My RFIs", share links
        // broken, and a new project with the same name would bring them back), so it is refused with a clear reason.
        // If another project still carries the same name, the RFIs still belong to it and the delete is allowed.
        final String normName = projectStatus.getProjectName() == null ? "" : projectStatus.getProjectName().trim().toLowerCase();
        if (!normName.isEmpty()) {
            Integer sameNameElsewhere = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM project_status WHERE TRIM(LOWER(project_name)) = ? AND id <> ?",
                    Integer.class, normName, id);
            boolean othersKeepName = sameNameElsewhere != null && sameNameElsewhere > 0;
            if (!othersKeepName) {
                Integer rfiCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM rfis WHERE TRIM(LOWER(project_name)) = ?", Integer.class, normName);
                if (rfiCount != null && rfiCount > 0) {
                    throw new org.springframework.web.server.ResponseStatusException(
                            org.springframework.http.HttpStatus.CONFLICT,
                            "This project has " + rfiCount + " RFI(s), so it cannot be deleted. "
                                    + "Its RFIs would be left behind without a project.");
                }
                // No RFIs left to protect: also remove what only existed for this project's RFI screens.
                jdbcTemplate.update("DELETE FROM rfi_project_contacts WHERE TRIM(LOWER(project_name)) = ?", normName);
                jdbcTemplate.update("UPDATE rfi_share_links SET is_active = FALSE WHERE project_id = ?", id);
            }
        }
        projectStatusRepository.delete(projectStatus);
    }
    
    @Override
    public List<ProjectStatus> getProjectStatusByClient(String client) {
        return projectStatusRepository.findByClient(client);
    }
    
    @Override
    public List<ProjectStatus> getProjectStatusByYear(String year) {
        return projectStatusRepository.findByYear(year);
    }
    
    @Override
    public List<ProjectStatus> getProjectStatusByClientAndYear(String client, String year) {
        return projectStatusRepository.findByClientAndYear(client, year);
    }

    /**
     * Propagates a project-status rename/re-client to every table that
     * stores the project name (and client) as denormalized plain text.
     * Matching is done case/whitespace-insensitively via TRIM(LOWER(...))
     * so minor formatting drift between tables doesn't cause a silent
     * zero-row match.
     */
    private void cascadeRename(String oldClient, String oldProjectName, String newClient, String newProjectName) {
        boolean projectNameChanged = oldProjectName != null && newProjectName != null
                && !oldProjectName.trim().equalsIgnoreCase(newProjectName.trim());
        boolean clientChanged = oldClient != null && newClient != null
                && !oldClient.trim().equalsIgnoreCase(newClient.trim());

        log.info(">>> cascadeRename check: projectNameChanged={}, clientChanged={}", projectNameChanged, clientChanged);

        if (!projectNameChanged && !clientChanged) {
            log.info(">>> Skipping cascade — neither project name nor client changed.");
            return;
        }

        if (oldProjectName == null || oldProjectName.isBlank()) {
            log.warn(">>> Skipping cascade — oldProjectName is null/blank, nothing reliable to match on.");
            return;
        }

        String effectiveNewClient = newClient != null ? newClient.trim() : oldClient;
        String effectiveNewProjectName = newProjectName != null ? newProjectName.trim() : oldProjectName;

        // Project master table — has both client and project_name columns.
        // int projectRows = jdbcTemplate.update(
        //         "UPDATE project SET project_name = ?, client = ? " +
        //                 "WHERE TRIM(LOWER(project_name)) = TRIM(LOWER(?)) " +
        //                 "AND (client IS NULL OR TRIM(LOWER(client)) = TRIM(LOWER(?)))",
        //         effectiveNewProjectName, effectiveNewClient, oldProjectName, oldClient
        // );

        // work_report — has both client and project columns.
        int workReportsUpdated = jdbcTemplate.update(
                "UPDATE work_report SET project = ?, client = ? " +
                        "WHERE TRIM(LOWER(project)) = TRIM(LOWER(?)) " +
                        "AND (client IS NULL OR TRIM(LOWER(client)) = TRIM(LOWER(?)))",
                effectiveNewProjectName, effectiveNewClient, oldProjectName, oldClient
        );

        // change_orders — no client column, match on project_name only.
        int changeOrdersUpdated = jdbcTemplate.update(
                "UPDATE change_orders SET project_name = ? WHERE TRIM(LOWER(project_name)) = TRIM(LOWER(?))",
                effectiveNewProjectName, oldProjectName
        );

        // documents — no client column, match on project_name only.
        int documentsUpdated = jdbcTemplate.update(
                "UPDATE documents SET project_name = ? WHERE TRIM(LOWER(project_name)) = TRIM(LOWER(?))",
                effectiveNewProjectName, oldProjectName
        );

        // ── RFI module (FIX) ─────────────────────────────────────────────────────────────
        // RFIs are tied to a project by its NAME (plain text), so a rename must carry them along.
        // Before, they were left under the old name: the project showed no RFIs, the client's share
        // link showed an empty page, and the next RFI restarted at RFI#001.
        // Only the project name is changed. Old email subjects / Gmail threads are NOT touched, so
        // replies and "Sync Gmail" keep finding the original conversations.
        if (projectNameChanged) {
            // Safety: if ANOTHER project's RFIs already use the new name, merging them could create two
            // RFIs with the same number. Stop (and undo the whole rename) instead of corrupting data.
            Integer alreadyUsingNewName = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM rfis WHERE TRIM(LOWER(project_name)) = TRIM(LOWER(?))",
                    Integer.class, effectiveNewProjectName);
            if (alreadyUsingNewName != null && alreadyUsingNewName > 0) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT,
                        "Cannot rename: RFIs already exist under the name \"" + effectiveNewProjectName
                                + "\". Choose a different project name.");
            }

            int rfisUpdated = jdbcTemplate.update(
                    "UPDATE rfis SET project_name = ? WHERE TRIM(LOWER(project_name)) = TRIM(LOWER(?))",
                    effectiveNewProjectName, oldProjectName);

            // Saved Send To / CC addresses of the project (one row per project name).
            // Skipped if the new name somehow already has its own row (it has a unique key).
            int contactsUpdated = jdbcTemplate.update(
                    "UPDATE rfi_project_contacts SET project_name = ? "
                            + "WHERE TRIM(LOWER(project_name)) = TRIM(LOWER(?)) "
                            + "AND NOT EXISTS (SELECT 1 FROM (SELECT id FROM rfi_project_contacts "
                            + "WHERE TRIM(LOWER(project_name)) = TRIM(LOWER(?))) existing_row)",
                    effectiveNewProjectName, oldProjectName, effectiveNewProjectName);

            // Client share links: they find the project by id so they keep working; this only
            // refreshes the name saved on the link for display.
            jdbcTemplate.update(
                    "UPDATE rfi_share_links SET project_name = ? WHERE TRIM(LOWER(project_name)) = TRIM(LOWER(?))",
                    effectiveNewProjectName, oldProjectName);

            log.info(">>> RFI cascade '{}' -> '{}': rfis={}, rfi_project_contacts={}",
                    oldProjectName, effectiveNewProjectName, rfisUpdated, contactsUpdated);

            // Make the public client pages reload right away instead of waiting for their cache to expire.
            publicRfiShareService.evictProjectAfterCommit(oldProjectName);
            publicRfiShareService.evictProjectAfterCommit(effectiveNewProjectName);
        }

        // log.info(">>> Cascade complete for '{}' -> '{}': project={}, work_report={}, change_orders={}, documents={}",
        //         oldProjectName, effectiveNewProjectName, projectRows, workReportsUpdated, changeOrdersUpdated, documentsUpdated);

        if (workReportsUpdated == 0) {
            log.warn(">>> WARNING: 0 rows matched in work_report for project='{}' client='{}'. " +
                    "Either no reports exist for this project/client combination, or the stored text " +
                    "differs beyond case/whitespace.", oldProjectName, oldClient);
        }
    }
}