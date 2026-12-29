package com.spartan.dms.controller;

import com.spartan.dms.dto.ApiResponse;
import com.spartan.dms.service.PortalOrderService;
import com.spartan.dms.service.PortalOrderService.BillRequest;
import com.spartan.dms.service.PortalOrderService.OrderView;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/*
 * DMS la DP (and Admin) SO orders paakka / handle panna.
 *   GET  /api/v1/portal-orders?status=PENDING
 *   POST /api/v1/portal-orders/{id}/accept   {note}
 *   POST /api/v1/portal-orders/{id}/reject   {reason}
 *   POST /api/v1/portal-orders/{id}/bill     {shopId?, note?, lines:[{itemId, productId?, quantity}]}
 *   POST /api/v1/portal-orders/{id}/deliver
 *   POST /api/v1/portal-orders/{id}/bill-photo   (multipart "file")
 *   GET  /api/v1/portal-orders/{id}/bill-photo
 */
@RestController
@RequestMapping("/api/v1/portal-orders")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN') or hasRole('DISTRIBUTOR')")
public class PortalOrderController {

    private final PortalOrderService service;

    @GetMapping
    public ResponseEntity<ApiResponse<List<OrderView>>> list(@RequestParam(required = false) String status) {
        return ResponseEntity.ok(service.listForCurrentUser(status));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<OrderView>> get(@PathVariable Long id) {
        return ResponseEntity.ok(service.get(id));
    }

    @PostMapping("/{id}/accept")
    public ResponseEntity<ApiResponse<OrderView>> accept(@PathVariable Long id,
                                                         @RequestBody(required = false) Map<String, String> body) {
        return ResponseEntity.ok(service.accept(id, body != null ? body.get("note") : null));
    }

    @PostMapping("/{id}/undo-accept")
    public ResponseEntity<ApiResponse<OrderView>> undoAccept(@PathVariable Long id) {
        return ResponseEntity.ok(service.undoAccept(id));
    }

    @PostMapping("/{id}/reject")
    public ResponseEntity<ApiResponse<OrderView>> reject(@PathVariable Long id,
                                                         @RequestBody(required = false) Map<String, String> body) {
        return ResponseEntity.ok(service.reject(id, body != null ? body.get("reason") : null));
    }

    @PostMapping("/{id}/bill")
    public ResponseEntity<ApiResponse<OrderView>> bill(@PathVariable Long id, @RequestBody BillRequest body) {
        return ResponseEntity.ok(service.bill(id, body));
    }

    /** Kai bill oda photo (proof). Bill podradhuku munnaadiyum, apparamum podalaam. */
    @PostMapping("/{id}/bill-photo")
    public ResponseEntity<ApiResponse<OrderView>> uploadBillPhoto(@PathVariable Long id,
                                                                  @RequestParam("file") MultipartFile file) {
        return ResponseEntity.ok(service.uploadBillPhoto(id, file));
    }

    @GetMapping("/{id}/bill-photo")
    public ResponseEntity<byte[]> billPhoto(@PathVariable Long id) {
        PortalOrderService.BillPhoto p = service.billPhoto(id);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(p.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(p.fileName(), java.nio.charset.StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(p.bytes());
    }

    /** Admin: munnaadi vandha "not linked" items ah DMS product oda link pannum. */
    @PostMapping("/relink-products")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<Integer>> relinkProducts() {
        int n = service.relinkUnlinkedItems();
        return ResponseEntity.ok(ApiResponse.<Integer>builder()
                .success(true).message(n + " item(s) linked").data(n).build());
    }

    @PostMapping("/{id}/deliver")
    public ResponseEntity<ApiResponse<OrderView>> deliver(@PathVariable Long id) {
        return ResponseEntity.ok(service.deliver(id));
    }
}
