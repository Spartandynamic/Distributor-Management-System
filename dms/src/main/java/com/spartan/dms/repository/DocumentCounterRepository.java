package com.spartan.dms.repository;

import com.spartan.dms.entity.DocumentCounter;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface DocumentCounterRepository extends JpaRepository<DocumentCounter, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM DocumentCounter c WHERE c.name = :name")
    Optional<DocumentCounter> lockByName(@Param("name") String name);

    /** Highest INV-<n> already saved (0 when there is none). */
    @Query(value = "SELECT COALESCE(MAX(CAST(SUBSTRING(invoice_number, 5) AS UNSIGNED)), 0) "
            + "FROM invoices WHERE invoice_number LIKE 'INV-%'", nativeQuery = true)
    long highestInvoiceNumber();
}
