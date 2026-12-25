package com.spartan.dms.config;

import com.spartan.dms.entity.DocumentCounter;
import com.spartan.dms.enums.InvoiceLevel;
import com.spartan.dms.repository.DocumentCounterRepository;
import com.spartan.dms.service.InvoiceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/**
 * Sets up one bill-number series per level (INVS- / INVD- / INVSH-).
 *
 * Bills still carrying the old shared INV-1001 style number are renumbered
 * once, oldest first, each in its own level's series. The stock movements and
 * product ledger lines of the bill get the new number too, because deleting a
 * bill finds its stock movements by that number. Later starts find no INV-
 * bills and change nothing.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InvoiceCounterInitializer implements CommandLineRunner {

    private final DocumentCounterRepository counters;
    private final JdbcTemplate jdbc;

    @Override
    @Transactional
    public void run(String... args) {
        for (InvoiceLevel level : InvoiceLevel.values()) {
            String name = InvoiceService.invoiceCounter(level);
            DocumentCounter counter = counters.lockByName(name).orElseGet(() -> new DocumentCounter(name,
                    counters.highestNumber(InvoiceService.invoicePrefix(level))));

            List<Map<String, Object>> old = jdbc.queryForList(
                    "SELECT id, invoice_number FROM invoices WHERE invoice_level = ? AND invoice_number LIKE 'INV-%' "
                            + "ORDER BY invoice_date, id", level.name());
            for (Map<String, Object> row : old) {
                String from = (String) row.get("invoice_number");
                counter.setLastValue(counter.getLastValue() + 1);
                String to = InvoiceService.formatInvoiceNumber(level, counter.getLastValue());
                // updated_at moves so the staff portal's next sync picks up the new number.
                jdbc.update("UPDATE invoices SET invoice_number = ?, updated_at = ?, version = COALESCE(version, 0) + 1 WHERE id = ?",
                        to, java.time.LocalDateTime.now(), row.get("id"));
                jdbc.update("UPDATE stock_movements SET reference_id = ? WHERE reference_type = 'INVOICE' AND reference_id = ?", to, from);
                jdbc.update("UPDATE product_ledger SET voucher_no = ? WHERE voucher_no = ?", to, from);
                log.info("Invoice {} is now {}", from, to);
            }
            counters.save(counter);
        }
    }
}
