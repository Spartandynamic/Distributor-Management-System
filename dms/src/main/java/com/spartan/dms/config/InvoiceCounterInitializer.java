package com.spartan.dms.config;

import com.spartan.dms.entity.DocumentCounter;
import com.spartan.dms.repository.DocumentCounterRepository;
import com.spartan.dms.service.InvoiceService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/** Creates the bill-number counter once, continuing after the highest number already used. */
@Component
@RequiredArgsConstructor
public class InvoiceCounterInitializer implements CommandLineRunner {

    private final DocumentCounterRepository counters;

    @Override
    public void run(String... args) {
        if (!counters.existsById(InvoiceService.INVOICE_COUNTER)) {
            counters.save(new DocumentCounter(InvoiceService.INVOICE_COUNTER,
                    Math.max(1000L, counters.highestInvoiceNumber())));
        }
    }
}
