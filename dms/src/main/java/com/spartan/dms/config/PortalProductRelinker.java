package com.spartan.dms.config;

import com.spartan.dms.service.PortalOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** App start aagumbodhu "not linked" SO order items ah DMS products oda link pannum. */
@Slf4j
@Component
@RequiredArgsConstructor
public class PortalProductRelinker {

    private final PortalOrderService portalOrderService;

    @EventListener(ApplicationReadyEvent.class)
    public void relinkOnStartup() {
        try {
            int n = portalOrderService.relinkUnlinkedItems();
            log.info("Portal SO order items linked to DMS products on startup: {}", n);
        } catch (Exception e) {
            log.warn("Portal product relink on startup failed: {}", e.getMessage());
        }
    }
}
