package com.spartan.dms.repository;

import com.spartan.dms.entity.Warehouse;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface WarehouseRepository extends JpaRepository<Warehouse, Long> {

    Optional<Warehouse> findBySuperStockistIdAndProductId(Long superStockistId, Long productId);

    Optional<Warehouse> findByDistributorIdAndProductId(Long distributorId, Long productId);

    // Same rows, locked until the bill is saved: two bills at the same moment
    // can't both read the same "available" quantity.
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query(
            "SELECT w FROM Warehouse w WHERE w.superStockist.id = :ownerId AND w.product.id = :productId")
    Optional<Warehouse> lockForSuperStockist(@org.springframework.data.repository.query.Param("ownerId") Long ownerId,
                                             @org.springframework.data.repository.query.Param("productId") Long productId);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query(
            "SELECT w FROM Warehouse w WHERE w.distributor.id = :ownerId AND w.product.id = :productId")
    Optional<Warehouse> lockForDistributor(@org.springframework.data.repository.query.Param("ownerId") Long ownerId,
                                           @org.springframework.data.repository.query.Param("productId") Long productId);

    List<Warehouse> findBySuperStockistId(Long superStockistId);

    List<Warehouse> findByDistributorId(Long distributorId);

    List<Warehouse> findBySuperStockistIdAndQuantityLessThanEqual(Long superStockistId, Integer threshold);

    List<Warehouse> findByDistributorIdAndQuantityLessThanEqual(Long distributorId, Integer threshold);

    boolean existsByProductId(Long productId);
}
