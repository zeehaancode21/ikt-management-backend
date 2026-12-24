package com.example.backend.repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.example.backend.dto.DocumentMetaView;
import com.example.backend.entity.Document;

@Repository
public interface DocumentRepository extends JpaRepository<Document, Long> {

    // ── Metadata-only reads (never touch the file_data column) ───────────────
    // "left join" keeps documents that are not in any folder.
    String META_SELECT =
            "select d.id as id, d.fileName as fileName, d.originalFileName as originalFileName, "
          + "d.fileType as fileType, d.fileSize as fileSize, d.description as description, "
          + "d.category as category, d.projectName as projectName, d.uploadedBy as uploadedBy, "
          + "d.uploadStatus as uploadStatus, d.uploadedAt as uploadedAt, f.id as folderId "
          + "from Document d left join d.folder f ";

    @Query(META_SELECT + "where d.id = :id")
    Optional<DocumentMetaView> findMetaById(@Param("id") Long id);

    /** Documents of many folders in ONE query (used to build the folder tree). */
    @Query(META_SELECT + "where f.id in :folderIds order by d.id")
    List<DocumentMetaView> findMetaByFolderIds(@Param("folderIds") Collection<Long> folderIds);

    /** True if the folder already holds files (the "leaf" rule), without loading them. */
    boolean existsByFolder_Id(Long folderId);

    /** Deletes every document in the given folders with ONE statement (no file bytes loaded). */
    @Modifying
    @Transactional
    @Query("delete from Document d where d.folder.id in :folderIds")
    int deleteAllInFolders(@Param("folderIds") Collection<Long> folderIds);

    /** deleteById() loads the entity (and its blob) first; this is a single DELETE. */
    @Modifying
    @Transactional
    @Query("delete from Document d where d.id = :id")
    int deleteDocumentById(@Param("id") Long id);

    @Modifying
    @Transactional
    void deleteByUploadedBy(String username);

}