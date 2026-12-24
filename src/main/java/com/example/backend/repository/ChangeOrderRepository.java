package com.example.backend.repository;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.backend.entity.ChangeOrder;

@Repository
public interface ChangeOrderRepository extends JpaRepository<ChangeOrder, Long> {

    List<ChangeOrder> findByProjectNameOrderByIdAsc(String projectName);

    /**
     * Change orders for MANY projects in a single query (used by the public
     * share view, which is polled repeatedly, so it must not issue one query
     * per project).
     */
    List<ChangeOrder> findByProjectNameInOrderByIdAsc(Collection<String> projectNames);

}