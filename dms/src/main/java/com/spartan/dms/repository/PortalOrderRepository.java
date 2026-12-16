package com.spartan.dms.repository;

import com.spartan.dms.entity.PortalOrder;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PortalOrderRepository extends JpaRepository<PortalOrder, Long> {

    Optional<PortalOrder> findByPortalOrderId(String portalOrderId);

    List<PortalOrder> findByDistributorIdOrderByIdDesc(Long distributorId);

    List<PortalOrder> findAllByOrderByIdDesc();

    List<PortalOrder> findByInvoiceId(Long invoiceId);

    List<PortalOrder> findByPortalOrderIdIn(Collection<String> portalOrderIds);

    // Portal sync: indha time ku apram maarina orders. Bill/payment maarinaalum
    // varanum, so invoice updated_at-um check pannurom.
    @Query("SELECT DISTINCT o FROM PortalOrder o LEFT JOIN o.invoice i " +
           "WHERE o.updatedAt > :since OR (i IS NOT NULL AND i.updatedAt > :since) " +
           "ORDER BY o.id ASC")
    List<PortalOrder> findChangedSince(@Param("since") LocalDateTime since);
}
