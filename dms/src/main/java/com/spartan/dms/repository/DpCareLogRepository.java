package com.spartan.dms.repository;

import com.spartan.dms.entity.DpCareLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface DpCareLogRepository extends JpaRepository<DpCareLog, Long> {

    List<DpCareLog> findByDistributorIdOrderByIdDesc(Long distributorId);

    @Query("SELECT l FROM DpCareLog l JOIN FETCH l.distributor d LEFT JOIN FETCH d.superStockist ORDER BY l.id ASC")
    List<DpCareLog> findAllWithDistributor();

    @Query("SELECT l FROM DpCareLog l JOIN FETCH l.distributor d LEFT JOIN FETCH d.superStockist " +
           "WHERE l.createdAt >= :from AND l.createdAt < :to ORDER BY l.id DESC")
    List<DpCareLog> findBetween(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);
}
