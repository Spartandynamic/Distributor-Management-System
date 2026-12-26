package com.spartan.dms.controller;

import com.spartan.dms.dto.ApiResponse;
import com.spartan.dms.service.PortalOrderService;
import com.spartan.dms.service.PortalOrderService.*;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/*
 * Staff portal SERVER mattum call pannum (browser illa). Header:
 *   X-Portal-Key : PORTAL_INTEGRATION_KEY  (DP phone header vendaam)
 *
 *   GET  /api/v1/integration/portal/sync/distributors        -> DMS DP list (portal DP list idhu dhaan)
 *   GET  /api/v1/integration/portal/sync/products            -> DMS products (SO order ku)
 *   POST /api/v1/integration/portal/sync/orders              -> SO order DMS ku anuppa
 *   POST /api/v1/integration/portal/sync/orders/{portalOrderId}/cancel {reason}
 *   GET  /api/v1/integration/portal/sync/orders/changes?since=2026-12-01T10:00:00
 *   GET  /api/v1/integration/portal/sync/orders/lookup?ids=A1,A2
 *   POST /api/v1/integration/portal/sync/shops/distributor   -> portal la shop DP maarunaa DMS shop la-um maatha
 *   GET  /api/v1/integration/portal/sync/primary?since=...  -> SS -> DP bills (Primary)
 *   GET  /api/v1/integration/portal/sync/dp-stock?from=2026-12-28 -> DP ku vandha stock (product pcs)
 */
@RestController
@RequestMapping("/api/v1/integration/portal/sync")
@RequiredArgsConstructor
@PreAuthorize("hasRole('PORTAL')")
public class PortalSyncController {

    private final PortalOrderService service;

    @GetMapping("/distributors")
    public ResponseEntity<ApiResponse<List<DistributorView>>> distributors() {
        return ResponseEntity.ok(service.distributorsForPortal());
    }

    @GetMapping("/products")
    public ResponseEntity<ApiResponse<List<ProductView>>> products() {
        return ResponseEntity.ok(service.productsForPortal());
    }

    @PostMapping("/orders")
    public ResponseEntity<ApiResponse<OrderView>> push(@RequestBody PortalOrderPush body) {
        return ResponseEntity.ok(service.receiveFromPortal(body));
    }

    @PostMapping("/orders/{portalOrderId}/cancel")
    public ResponseEntity<ApiResponse<OrderView>> cancel(@PathVariable String portalOrderId,
                                                         @RequestBody(required = false) Map<String, String> body) {
        return ResponseEntity.ok(service.cancelFromPortal(portalOrderId, body != null ? body.get("reason") : null));
    }

    @GetMapping("/orders/changes")
    public ResponseEntity<ApiResponse<List<OrderView>>> changes(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime since) {
        return ResponseEntity.ok(service.changesSince(since));
    }

    @GetMapping("/orders/lookup")
    public ResponseEntity<ApiResponse<List<OrderView>>> lookup(@RequestParam String ids) {
        List<String> list = Arrays.stream(ids.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        return ResponseEntity.ok(service.byPortalIds(list));
    }

    @PostMapping("/dp-logins")
    public ResponseEntity<ApiResponse<Map<String, Object>>> dpLogins(@RequestBody List<DpLogin> body) {
        return ResponseEntity.ok(service.syncDpLogins(body));
    }

    @PostMapping("/shops/distributor")
    public ResponseEntity<ApiResponse<Map<String, Object>>> shopDistributors(@RequestBody List<ShopDistributor> body) {
        return ResponseEntity.ok(service.moveShops(body));
    }

    @GetMapping("/primary")
    public ResponseEntity<ApiResponse<List<PrimaryBill>>> primary(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime since) {
        return ResponseEntity.ok(service.primarySince(since));
    }

    @GetMapping("/dp-stock")
    public ResponseEntity<ApiResponse<List<DpStockRow>>> dpStock(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate from) {
        return ResponseEntity.ok(service.dpStockSince(from));
    }
}
