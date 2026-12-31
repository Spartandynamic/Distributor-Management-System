package com.spartan.dms.service;

import com.spartan.dms.dto.ApiResponse;
import com.spartan.dms.dto.WarehouseResponse;
import com.spartan.dms.entity.Warehouse;
import com.spartan.dms.repository.ProductRepository;
import com.spartan.dms.repository.WarehouseRepository;
import com.spartan.dms.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Scoped stock viewing across all 3 tiers. Company-level stock lives on
 * Product.stockQuantity directly (see Warehouse entity javadoc); Super
 * Stockist and Distributor stock are Warehouse rows.
 */
@Service
@RequiredArgsConstructor
public class WarehouseService {

    private final WarehouseRepository warehouseRepository;
    private final ProductRepository productRepository;
    private final com.spartan.dms.repository.ProductDistributorPriceRepository productDistributorPriceRepository;
    private final com.spartan.dms.repository.ProductSuperStockistPriceRepository productSuperStockistPriceRepository;
    private final SecurityUtils securityUtils;
    private final com.spartan.dms.repository.SuperStockistRepository superStockistRepository;
    private final com.spartan.dms.repository.DistributorRepository distributorRepository;
    private final ProductLedgerService productLedgerService;
    private final AuditLogService auditLogService;

    /**
     * Sets what a Super Stockist really has on hand. No bill is made, no money
     * is owed and Company stock is not touched; the difference is written to
     * the Product Ledger and the Audit Log.
     */
    @org.springframework.transaction.annotation.Transactional
    public ApiResponse<List<WarehouseResponse>> saveSuperStockistStockCount(
            Long superStockistId, com.spartan.dms.dto.StockCountRequest request) {

        if (!securityUtils.isAdmin()) {
            throw new com.spartan.dms.exception.ForbiddenException("Only an admin can enter Super Stockist stock");
        }
        var superStockist = superStockistRepository.findById(superStockistId)
                .orElseThrow(() -> new com.spartan.dms.exception.ResourceNotFoundException("Super Stockist not found"));
        if (request.items() == null || request.items().isEmpty()) {
            throw new com.spartan.dms.exception.BadRequestException("Enter the stock of at least one product");
        }

        String actor = securityUtils.getCurrentUser().getUsername();
        java.util.Set<Long> seen = new java.util.HashSet<>();
        int changed = 0;
        // Always lock in the same order as other saves of this screen.
        for (var line : request.items().stream()
                .sorted(java.util.Comparator.comparing(l -> l.productId() == null ? 0L : l.productId())).toList()) {
            if (line.productId() == null || line.quantity() == null || line.quantity() < 0) {
                throw new com.spartan.dms.exception.BadRequestException("Stock must be 0 or more for every product");
            }
            var product = productRepository.findById(line.productId())
                    .orElseThrow(() -> new com.spartan.dms.exception.ResourceNotFoundException(
                            "Product not found: " + line.productId()));
            if (!seen.add(line.productId())) {
                throw new com.spartan.dms.exception.BadRequestException(product.getProductName() + " is entered twice");
            }

            Warehouse row = warehouseRepository.lockForSuperStockist(superStockistId, product.getId())
                    .orElseGet(() -> Warehouse.builder()
                            .ownerType(com.spartan.dms.enums.OwnerType.SUPER_STOCKIST)
                            .superStockist(superStockist).product(product).quantity(0).build());
            int before = row.getQuantity();
            if (line.previousQuantity() != null && line.previousQuantity() != before) {
                throw new com.spartan.dms.exception.BadRequestException("Stock of " + product.getProductName()
                        + " changed to " + before + " while this form was open. Open it again and re-check.");
            }
            int diff = line.quantity() - before;
            if (diff == 0) {
                continue;
            }
            boolean firstEntry = row.getId() == null;
            row.setQuantity(line.quantity());
            warehouseRepository.save(row);

            ProductLedgerService.LedgerBuilder entry = new ProductLedgerService.LedgerBuilder();
            entry.transactionDateTime = java.time.LocalDateTime.now();
            entry.voucherNo = "STOCK-COUNT";
            entry.product = product;
            entry.unitCost = product.getSsPrice();
            entry.performedBy = actor;
            entry.transactionType = firstEntry
                    ? com.spartan.dms.enums.LedgerTransactionType.OPENING_STOCK
                    : com.spartan.dms.enums.LedgerTransactionType.MANUAL_STOCK_CORRECTION;
            entry.ownerType = com.spartan.dms.enums.OwnerType.SUPER_STOCKIST;
            entry.superStockist = superStockist;
            if (diff > 0) {
                entry.inQuantity = java.math.BigDecimal.valueOf(diff);
            } else {
                entry.outQuantity = java.math.BigDecimal.valueOf(-diff);
            }
            entry.remarks = "Stock on hand entered by Admin: " + before + " -> " + line.quantity();
            productLedgerService.record(entry);
            changed++;
        }

        if (changed > 0) {
            auditLogService.log("UPDATE", "WAREHOUSE", superStockistId, "Stock on hand of "
                    + superStockist.getSuperStockistName() + " entered for " + changed + " product(s)");
        }
        return getSuperStockistWarehouse(superStockistId);
    }

    public ApiResponse<List<WarehouseResponse>> getMyWarehouse() {

        List<Warehouse> rows;
        if (securityUtils.isSuperStockist()) {
            rows = warehouseRepository.findBySuperStockistId(securityUtils.getScopedSuperStockistId());
        } else if (securityUtils.isAdmin()) {
            rows = warehouseRepository.findAll();
        } else {
            rows = warehouseRepository.findByDistributorId(securityUtils.getScopedDistributorId());
        }

        return ApiResponse.<List<WarehouseResponse>>builder()
                .success(true)
                .message("Warehouse stock")
                .data(rows.stream().map(this::toResponse).collect(Collectors.toList()))
                .build();
    }

    /**
     * Every active product with the quantity the calling distributor's OWN
     * Super Stockist has on hand (0 when none). Quantities only: the Super
     * Stockist's purchase rate is never sent to a distributor.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public ApiResponse<List<WarehouseResponse>> getMySuperStockistStock() {

        if (!securityUtils.isDistributor()) {
            throw new com.spartan.dms.exception.ForbiddenException("Only a distributor can view this");
        }
        var distributor = distributorRepository.findById(securityUtils.getScopedDistributorId())
                .orElseThrow(() -> new com.spartan.dms.exception.ResourceNotFoundException("Distributor not found"));
        var superStockist = distributor.getSuperStockist();
        if (superStockist == null) {
            return ApiResponse.<List<WarehouseResponse>>builder()
                    .success(true).message("No Super Stockist assigned").data(List.of()).build();
        }

        java.util.Map<Long, Integer> onHand = warehouseRepository.findBySuperStockistId(superStockist.getId()).stream()
                .filter(w -> w.getProduct() != null)
                .collect(Collectors.toMap(w -> w.getProduct().getId(),
                        w -> w.getQuantity() == null ? 0 : w.getQuantity(), Integer::sum));

        List<WarehouseResponse> rows = productRepository.findAll().stream()
                .filter(p -> !Boolean.FALSE.equals(p.getActive()))
                .map(p -> WarehouseResponse.builder()
                        .ownerType(com.spartan.dms.enums.OwnerType.SUPER_STOCKIST.name())
                        .superStockistId(superStockist.getId())
                        .superStockistName(superStockist.getSuperStockistName())
                        .productId(p.getId())
                        .productName(p.getProductName())
                        .productCode(p.getProductCode())
                        .quantity(Math.max(0, onHand.getOrDefault(p.getId(), 0)))
                        .build())
                .collect(Collectors.toList());

        return ApiResponse.<List<WarehouseResponse>>builder()
                .success(true).message("Super Stockist stock").data(rows).build();
    }

    public ApiResponse<List<WarehouseResponse>> getSuperStockistWarehouse(Long superStockistId) {

        securityUtils.assertSuperStockistAccess(superStockistId);

        List<Warehouse> rows = warehouseRepository.findBySuperStockistId(superStockistId);

        return ApiResponse.<List<WarehouseResponse>>builder()
                .success(true)
                .message("Super Stockist warehouse stock")
                .data(rows.stream().map(this::toResponse).collect(Collectors.toList()))
                .build();
    }

    public ApiResponse<List<WarehouseResponse>> getDistributorWarehouse(Long distributorId) {

        securityUtils.assertDistributorAccess(distributorId);

        List<Warehouse> rows = warehouseRepository.findByDistributorId(distributorId);

        return ApiResponse.<List<WarehouseResponse>>builder()
                .success(true)
                .message("Distributor warehouse stock")
                .data(rows.stream().map(this::toResponse).collect(Collectors.toList()))
                .build();
    }

    // Admin-only: the Company root stock, straight off Product.stockQuantity.
    public ApiResponse<List<WarehouseResponse>> getCompanyStock() {

        if (!securityUtils.isAdmin()) {
            throw new com.spartan.dms.exception.ForbiddenException("Only an admin can view Company stock");
        }

        List<WarehouseResponse> responses = productRepository.findAll().stream()
                .map(p -> WarehouseResponse.builder()
                        .ownerType("COMPANY")
                        .productId(p.getId())
                        .productName(p.getProductName())
                        .productCode(p.getProductCode())
                        .quantity(p.getStockQuantity())
                        .mrp(p.getMrp())
                        .unitPrice(p.getSsPrice())
                        .build())
                .collect(Collectors.toList());

        return ApiResponse.<List<WarehouseResponse>>builder()
                .success(true)
                .message("Company stock")
                .data(responses)
                .build();
    }

    private WarehouseResponse toResponse(Warehouse w) {
        return WarehouseResponse.builder()
                .id(w.getId())
                .ownerType(w.getOwnerType() != null ? w.getOwnerType().name() : null)
                .superStockistId(w.getSuperStockist() != null ? w.getSuperStockist().getId() : null)
                .superStockistName(w.getSuperStockist() != null ? w.getSuperStockist().getSuperStockistName() : null)
                .distributorId(w.getDistributor() != null ? w.getDistributor().getId() : null)
                .distributorName(w.getDistributor() != null ? w.getDistributor().getDistributorName() : null)
                .productId(w.getProduct() != null ? w.getProduct().getId() : null)
                .productName(w.getProduct() != null ? w.getProduct().getProductName() : null)
                .productCode(w.getProduct() != null ? w.getProduct().getProductCode() : null)
                .quantity(w.getQuantity())
                .mrp(w.getProduct() != null ? w.getProduct().getMrp() : null)
                .unitPrice(tierPrice(w))
                .build();
    }

    // The rate THIS warehouse's owner actually bought at. Mirrors
    // PurchaseReturnService.resolveRolePrice() exactly -- a per-party
    // negotiated rate wins over the product's default tier rate -- so the
    // price shown on the Purchase Return screen is the same number the
    // backend will credit. Deliberately not MRP: returns credit what the
    // owner paid, not the retail price.
    private java.math.BigDecimal tierPrice(Warehouse w) {
        if (w.getProduct() == null) {
            return null;
        }
        Long productId = w.getProduct().getId();
        if (w.getOwnerType() == com.spartan.dms.enums.OwnerType.SUPER_STOCKIST && w.getSuperStockist() != null) {
            return productSuperStockistPriceRepository
                    .findByProductIdAndSuperStockistId(productId, w.getSuperStockist().getId())
                    .map(com.spartan.dms.entity.ProductSuperStockistPrice::getPrice)
                    .orElse(w.getProduct().getSsPrice());
        }
        if (w.getDistributor() != null) {
            return productDistributorPriceRepository
                    .findByProductIdAndDistributorId(productId, w.getDistributor().getId())
                    .map(com.spartan.dms.entity.ProductDistributorPrice::getPrice)
                    .orElse(w.getProduct().getDistributorPrice());
        }
        return w.getProduct().getDistributorPrice();
    }
}
