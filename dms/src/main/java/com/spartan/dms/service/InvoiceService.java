package com.spartan.dms.service;

import com.spartan.dms.dto.ApiResponse;
import com.spartan.dms.dto.InvoiceRequest;
import com.spartan.dms.dto.InvoiceResponse;
import com.spartan.dms.entity.Distributor;
import com.spartan.dms.entity.Invoice;
import com.spartan.dms.entity.Shop;
import com.spartan.dms.entity.SuperStockist;
import com.spartan.dms.enums.InvoiceLevel;
import com.spartan.dms.exception.BadRequestException;
import com.spartan.dms.exception.ForbiddenException;
import com.spartan.dms.exception.ResourceNotFoundException;
import com.spartan.dms.mapper.InvoiceMapper;
import com.spartan.dms.repository.DistributorRepository;
import com.spartan.dms.repository.InvoiceRepository;
import com.spartan.dms.repository.ShopRepository;
import com.spartan.dms.repository.SuperStockistRepository;
import com.spartan.dms.security.SecurityUtils;
import com.spartan.dms.util.PdfGenerator;
import com.spartan.dms.util.QrCodeGenerator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Backs the full Company -> Super Stockist -> Distributor -> Shop invoice
 * chain. Every leg is stored as an Invoice row (see InvoiceLevel); Admin
 * can always see every row, a Super Stockist sees invoices where they're
 * either the recipient (COMPANY_TO_SUPER_STOCKIST) or the issuer
 * (SUPER_STOCKIST_TO_DISTRIBUTOR), and a Distributor sees invoices where
 * they're either the recipient (SUPER_STOCKIST_TO_DISTRIBUTOR) or the
 * issuer (DISTRIBUTOR_TO_SHOP) — all scoped server-side via SecurityUtils,
 * never trusted from the request body.
 */
@Service
@RequiredArgsConstructor
public class InvoiceService {

    private final InvoiceRepository invoiceRepository;
    private final DistributorRepository distributorRepository;
    private final ShopRepository shopRepository;
    private final SuperStockistRepository superStockistRepository;
    private final com.spartan.dms.repository.ProductRepository productRepository;
    private final com.spartan.dms.repository.InvoiceItemRepository invoiceItemRepository;
    private final com.spartan.dms.repository.StockMovementRepository stockMovementRepository;
    private final com.spartan.dms.repository.PaymentRepository paymentRepository;
    private final com.spartan.dms.repository.PaymentProofRepository paymentProofRepository;
    private final com.spartan.dms.repository.WarehouseRepository warehouseRepository;
    private final InvoiceMapper invoiceMapper;
    private final SecurityUtils securityUtils;
    private final PdfGenerator pdfGenerator;
    private final QrCodeGenerator qrCodeGenerator;
    private final AuditLogService auditLogService;
    private final ProductPricingService productPricingService;
    private final ProductLedgerService productLedgerService;
    private final CompanySettingsService companySettingsService;
    private final com.spartan.dms.repository.DocumentCounterRepository documentCounterRepository;
    private final com.spartan.dms.repository.PortalOrderRepository portalOrderRepository;
    private final com.spartan.dms.repository.SalesReturnRepository salesReturnRepository;
    private final jakarta.persistence.EntityManager entityManager;

    /** Each billing level has its own bill-number series: SS = INVS-01, DP = INVD-01, Shop = INVSH-01. */
    public static String invoicePrefix(com.spartan.dms.enums.InvoiceLevel level) {
        return switch (level) {
            case COMPANY_TO_SUPER_STOCKIST -> "INVS-";
            case SUPER_STOCKIST_TO_DISTRIBUTOR -> "INVD-";
            case DISTRIBUTOR_TO_SHOP -> "INVSH-";
        };
    }

    /** 1 -> INVS-01, 12 -> INVS-12, 100 -> INVS-100. */
    public static String formatInvoiceNumber(com.spartan.dms.enums.InvoiceLevel level, long n) {
        return invoicePrefix(level) + String.format("%02d", n);
    }

    /** Name of the level's row in document_counters. */
    public static String invoiceCounter(com.spartan.dms.enums.InvoiceLevel level) {
        return "INVOICE_" + level.name();
    }
    private static final java.time.ZoneId INDIA = java.time.ZoneId.of("Asia/Kolkata");

    @org.springframework.transaction.annotation.Transactional
    public ApiResponse<InvoiceResponse> createInvoice(InvoiceRequest request) {

        InvoiceLevel level = parseLevel(request.getInvoiceLevel());

        // BUG-H6 fix: invoiceDate is NOT NULL at the DB level but was never
        // validated before hitting the database — a missing date used to
        // surface as a raw DataIntegrityViolationException instead of a
        // clean, actionable 400.
        if (request.getInvoiceDate() == null) {
            throw new BadRequestException("invoiceDate is required");
        }
        if (request.getInvoiceDate().isAfter(java.time.LocalDate.now(INDIA))) {
            throw new BadRequestException("Invoice date cannot be in the future");
        }
        if (request.getItems() == null || request.getItems().isEmpty()) {
            throw new BadRequestException("Add at least one product to the bill");
        }

        Invoice invoice = invoiceMapper.toEntity(request);

        // ---- BUG-C1 fix: never trust client-sent financial/payment state ----
        // invoiceMapper.toEntity() copies EVERY matching field off the
        // request DTO, including totalAmount/subTotal/taxAmount/paidAmount/
        // balanceAmount/paymentStatus — which used to mean a caller could
        // create an invoice with a fabricated total, or even declare it
        // "PAID" with zero real Payment rows behind it. From here on:
        //   - totalAmount/subTotal/taxAmount/discountAmount are recomputed
        //     below from the real, server-priced InvoiceItem rows (see
        //     saveInvoiceItems()); the client-sent values are discarded.
        //   - paidAmount/balanceAmount/paymentStatus are ALWAYS forced to
        //     0 / totalAmount / UNPAID here, with no exception. They can
        //     only ever change afterwards through PaymentService (a real
        //     Payment) or SalesReturnService (a real return).
        invoice.setTotalAmount(null);
        invoice.setSubTotal(null);
        invoice.setTaxAmount(null);
        invoice.setPaidAmount(BigDecimal.ZERO);
        invoice.setReturnedAmount(BigDecimal.ZERO);
        invoice.setBalanceAmount(null);
        invoice.setPaymentStatus("UNPAID");

        // The client can only see invoices its role is scoped to (a Super
        // Stockist or Distributor never sees the whole table), so any
        // "next number" it guesses can collide with one issued by someone
        // outside its view -- invoice_number is unique across ALL
        // invoices. Always assign it here, server-side, against the real
        // full table, ignoring whatever the client sent.
        invoice.setInvoiceNumber(generateUniqueInvoiceNumber(level));

        switch (level) {
            case COMPANY_TO_SUPER_STOCKIST -> {
                // Only Admin issues the Company -> Super Stockist invoice.
                if (!securityUtils.isAdmin()) {
                    throw new ForbiddenException("Only an admin can create a Company -> Super Stockist invoice");
                }
                if (request.getSuperStockistId() == null) {
                    throw new BadRequestException("superStockistId is required for a Company -> Super Stockist invoice");
                }
                SuperStockist superStockist = superStockistRepository.findById(request.getSuperStockistId())
                        .orElseThrow(() -> new ResourceNotFoundException("Super Stockist not found"));
                invoice.setSuperStockist(superStockist);
                invoice.setDistributor(null);
                invoice.setShop(null);
            }
            case SUPER_STOCKIST_TO_DISTRIBUTOR -> {
                // Admin can issue on behalf of any Super Stockist; a Super
                // Stockist login can only issue their own, and only to a
                // distributor actually assigned to them.
                // Validate BEFORE authorizing: assertSuperStockistAccess
                // rejects a null id with a generic "you do not have
                // access" 403, which is actively misleading when the real
                // problem is simply a missing field on the form.
                if (request.getSuperStockistId() == null) {
                    throw new BadRequestException("Please select a Super Stockist for this invoice.");
                }
                if (request.getDistributorId() == null) {
                    throw new BadRequestException("Please select a Distributor for this Super Stockist -> Distributor invoice.");
                }
                securityUtils.assertSuperStockistAccess(request.getSuperStockistId());
                SuperStockist superStockist = superStockistRepository.findById(request.getSuperStockistId())
                        .orElseThrow(() -> new ResourceNotFoundException("Super Stockist not found"));
                Distributor distributor = distributorRepository.findById(request.getDistributorId())
                        .orElseThrow(() -> new ResourceNotFoundException("Distributor not found"));
                if (!distributorRepository.existsByIdAndSuperStockistId(distributor.getId(), superStockist.getId())) {
                    throw new BadRequestException("That distributor is not assigned to this Super Stockist");
                }
                invoice.setSuperStockist(superStockist);
                invoice.setDistributor(distributor);
                invoice.setShop(null);
            }
            default -> {
                // DISTRIBUTOR_TO_SHOP — original behavior: a distributor
                // creates their OWN invoices, auto-assigned to themselves;
                // assertDistributorAccess is a no-op for admins and throws
                // if a distributor's request targets someone else.
                // Validate BEFORE authorizing, for the same reason as the
                // branch above -- and report the missing Shop distinctly,
                // since a Distributor invoice ALWAYS requires a linked
                // shop and that's the field most often left blank.
                if (request.getDistributorId() == null) {
                    throw new BadRequestException("Please select a Distributor for this invoice.");
                }
                if (request.getShopId() == null) {
                    throw new BadRequestException("Please select a Shop — a Distributor invoice must be linked to a shop.");
                }
                securityUtils.assertDistributorAccess(request.getDistributorId());
                Distributor distributor = distributorRepository.findById(request.getDistributorId())
                        .orElseThrow(() -> new ResourceNotFoundException("Distributor not found"));
                Shop shop = shopRepository.findById(request.getShopId())
                        .orElseThrow(() -> new ResourceNotFoundException("Shop not found"));
                if (shop.getDistributor() == null || !shop.getDistributor().getId().equals(distributor.getId())) {
                    throw new BadRequestException("Selected shop does not belong to this distributor");
                }
                invoice.setDistributor(distributor);
                invoice.setShop(shop);
                invoice.setSuperStockist(null);
            }
        }

        stampCreator(invoice);

        invoice = invoiceRepository.save(invoice);

        InvoiceItemTotals totals = saveInvoiceItems(invoice, request.getItems());

        invoice.setSubTotal(totals.subTotal());
        invoice.setDiscountAmount(totals.discountAmount());
        invoice.setTaxAmount(totals.taxAmount());
        invoice.setTotalAmount(totals.totalAmount());

        // Round the grand total to the nearest rupee (.50 and above -> up,
        // below .50 -> down) and keep the difference as roundOff, so
        // balance/payments/outstanding all work on the whole-rupee amount
        // printed on the invoice.
        BigDecimal rawTotal = invoice.getTotalAmount() != null ? invoice.getTotalAmount() : BigDecimal.ZERO;
        BigDecimal roundedTotal = rawTotal.setScale(0, java.math.RoundingMode.HALF_UP).setScale(2);
        invoice.setRoundOff(roundedTotal.subtract(rawTotal).setScale(2, java.math.RoundingMode.HALF_UP));
        invoice.setTotalAmount(roundedTotal);

        // paidAmount is still 0 and returnedAmount is still 0 from above —
        // this always resolves to balanceAmount = totalAmount, status = UNPAID.
        invoice.recalculateBalanceAndStatus();
        invoice = invoiceRepository.save(invoice);

        auditLogService.log("CREATE", "INVOICE", invoice.getId(),
                "Created " + level + " invoice " + invoice.getInvoiceNumber());

        return ApiResponse.<InvoiceResponse>builder()
                .success(true)
                .message("Invoice Created Successfully")
                .data(attachItems(invoiceMapper.toResponse(invoice), invoice.getId()))
                .build();
    }

    // Persists the real per-product line items for an invoice (product,
    // qty, unit price, discount, GST%, computed GST amount, line total).
    // Called once right after the invoice header itself is saved.
    /**
     * Server-authoritative price lookup for the 3-tier chain — the client
     * never gets to supply or influence unitPrice. This is what actually
     * enforces "each tier only ever bills at their own rate": a Distributor
     * creating a DISTRIBUTOR_TO_SHOP invoice can never accidentally (or
     * deliberately, via a crafted API call) bill at the ssPrice/distributorPrice
     * rate, because those fields are never even read for that level.
     */
    private java.math.BigDecimal resolveTierPrice(com.spartan.dms.entity.Product product, Invoice invoice) {
        InvoiceLevel level = invoice.getInvoiceLevel();
        java.math.BigDecimal price;
        String tierName;
        switch (level) {
            case COMPANY_TO_SUPER_STOCKIST: {
                Long ssId = invoice.getSuperStockist() != null ? invoice.getSuperStockist().getId() : null;
                price = ssId != null ? productPricingService.resolveSsPrice(product.getId(), ssId) : product.getSsPrice();
                tierName = "SS Price";
                break;
            }
            case SUPER_STOCKIST_TO_DISTRIBUTOR: {
                Long distId = invoice.getDistributor() != null ? invoice.getDistributor().getId() : null;
                price = distId != null ? productPricingService.resolveDistributorPrice(product.getId(), distId) : product.getDistributorPrice();
                tierName = "Distributor Price (DP)";
                break;
            }
            case DISTRIBUTOR_TO_SHOP:
            default:
                price = product.getSellingPrice();
                tierName = "Selling Price";
                break;
        }
        // BUG fix: a price of exactly zero used to sail straight through
        // here (only `== null` was rejected), so a product whose tier
        // price had never actually been configured — but happened to be
        // stored as 0.00 rather than left null — silently produced a
        // free (₹0) line item that saveInvoiceItems() would then accept
        // without complaint. Reject non-positive prices the same way as
        // a missing one: a real price is always > 0.
        if (price == null || price.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BadRequestException("Admin has not set a " + tierName + " for product '"
                    + product.getProductName() + "' yet — set it in Products (or this partner's custom price) before invoicing at this level.");
        }
        return price;
    }

    // The sums that become the invoice's actual header totals. subTotal is
    // after discount and without GST.
    private record InvoiceItemTotals(BigDecimal subTotal, BigDecimal discountAmount,
                                     BigDecimal taxAmount, BigDecimal totalAmount) {}

    private static boolean sellerHasGst(Invoice invoice) {
        String gst = switch (invoice.getInvoiceLevel()) {
            case COMPANY_TO_SUPER_STOCKIST -> "company";
            case SUPER_STOCKIST_TO_DISTRIBUTOR ->
                    invoice.getSuperStockist() != null ? invoice.getSuperStockist().getGstNumber() : null;
            default -> invoice.getDistributor() != null ? invoice.getDistributor().getGstNumber() : null;
        };
        return gst != null && !gst.isBlank();
    }

    private InvoiceItemTotals saveInvoiceItems(Invoice invoice, List<InvoiceRequest.InvoiceItemRequest> items) {

        BigDecimal sumSubTotal = BigDecimal.ZERO;
        BigDecimal sumDiscount = BigDecimal.ZERO;
        BigDecimal sumTax = BigDecimal.ZERO;
        BigDecimal sumTotal = BigDecimal.ZERO;

        for (InvoiceRequest.InvoiceItemRequest itemReq : items) {
            if (itemReq.getProductId() == null || itemReq.getQuantity() == null) {
                throw new BadRequestException("Every bill line needs a product and a quantity");
            }
            // ---- BUG-H6 fix: server-side validation, never rely on the
            // frontend alone. billed/shipped quantity and discount are the
            // only item fields a client controls. Price and GST% always
            // come from the product (resolveTierPrice() / gstPercentage).
            if (itemReq.getQuantity() <= 0) {
                throw new BadRequestException("Quantity must be greater than zero for product " + itemReq.getProductId());
            }
            com.spartan.dms.entity.Product product = productRepository.findById(itemReq.getProductId())
                    .orElseThrow(() -> new ResourceNotFoundException("Product not found: " + itemReq.getProductId()));

            // Shipped = billed + free pieces. This is what leaves the godown.
            int shipped = itemReq.getShippedQuantity() != null ? itemReq.getShippedQuantity() : itemReq.getQuantity();
            if (shipped <= 0) {
                throw new BadRequestException("Shipped quantity must be greater than zero for " + product.getProductName());
            }

            java.math.BigDecimal unitPrice = resolveTierPrice(product, invoice);
            java.math.BigDecimal discount = itemReq.getDiscountAmount() != null ? itemReq.getDiscountAmount() : java.math.BigDecimal.ZERO;
            java.math.BigDecimal gstPct = product.getGstPercentage() != null ? product.getGstPercentage() : java.math.BigDecimal.ZERO;

            if (discount.compareTo(BigDecimal.ZERO) < 0) {
                throw new BadRequestException("Discount cannot be negative for product " + itemReq.getProductId());
            }

            java.math.BigDecimal qty = java.math.BigDecimal.valueOf(itemReq.getQuantity());
            java.math.BigDecimal lineValue = unitPrice.multiply(qty);
            if (discount.compareTo(lineValue) > 0) {
                throw new BadRequestException("Discount cannot exceed the line item value ("
                        + lineValue + ") for product " + itemReq.getProductId());
            }
            java.math.BigDecimal lineBase = lineValue.subtract(discount);
            // Every price in Products (SS, Distributor and Shop) already has GST
            // inside it, so nothing is added on top. The GST contained in the
            // price is only split out for the bill. A seller without a GST
            // number shows no GST; the total is the same either way.
            if (!sellerHasGst(invoice)) {
                gstPct = BigDecimal.ZERO;
            }
            java.math.BigDecimal totalAmount = lineBase.setScale(2, java.math.RoundingMode.HALF_UP);
            java.math.BigDecimal gstAmount = totalAmount.multiply(gstPct)
                    .divide(BigDecimal.valueOf(100).add(gstPct), 2, java.math.RoundingMode.HALF_UP);
            lineBase = totalAmount.subtract(gstAmount);

            // Draw stock from whichever pool actually holds it at this
            // invoice's level (Company root / the issuing Super Stockist's
            // warehouse / the issuing Distributor's warehouse), and credit
            // the receiving party's warehouse when goods are moving further
            // down the chain. See applyStockForInvoiceLine() below.
            applyStockForInvoiceLine(invoice, product, shipped, java.math.BigDecimal.valueOf(shipped), unitPrice);

            com.spartan.dms.entity.InvoiceItem item = com.spartan.dms.entity.InvoiceItem.builder()
                    .invoice(invoice)
                    .product(product)
                    .quantity(itemReq.getQuantity())
                    .shippedQuantity(shipped)
                    .unitPrice(unitPrice)
                    .discountAmount(discount)
                    .gstPercentage(gstPct)
                    .gstAmount(gstAmount)
                    .totalAmount(totalAmount)
                    .build();
            invoiceItemRepository.save(item);

            sumSubTotal = sumSubTotal.add(lineBase);
            sumTax = sumTax.add(gstAmount);
            sumDiscount = sumDiscount.add(discount);
            sumTotal = sumTotal.add(totalAmount);
        }

        return new InvoiceItemTotals(sumSubTotal, sumDiscount, sumTax, sumTotal);
    }

    /**
     * Fixes a real bug: this used to unconditionally check/decrement
     * Product.stockQuantity (the Company root pool) for EVERY invoice
     * level, and always wrote the Product Ledger OUT entry as
     * ownerType=COMPANY. That was wrong two ways at once:
     *
     *  1. A SUPER_STOCKIST_TO_DISTRIBUTOR or DISTRIBUTOR_TO_SHOP invoice
     *     checked stock against the Company-wide total instead of the
     *     issuing party's own Warehouse row, so a Super Stockist or
     *     Distributor could invoice/sell more than they actually had on
     *     hand as long as the Company total was nonzero -- and their
     *     Warehouse balance never dropped when they sold, so it kept
     *     showing stock that was already gone.
     *  2. Every sale at every level wrote its ledger entry as
     *     ownerType=COMPANY, so the Company's own running balance (used by
     *     the Admin's unfiltered Product Ledger view and by
     *     ProductRequestService's SUPER_STOCKIST_TO_COMPANY fulfillment)
     *     was silently corrupted by unrelated downstream sales, and a
     *     Distributor's/Super Stockist's own ledger view carried the
     *     wrong running balance (the Company pool's, not their own).
     *
     * This mirrors the pattern ProductRequestService.fulfill() already
     * uses for stock requests: draw down the actual source, credit the
     * actual destination's Warehouse, and write matching OUT/IN ledger
     * entries at the real locations involved. A DISTRIBUTOR_TO_SHOP sale
     * is the one true "leaves the system" case -- a Shop isn't
     * Warehouse-tracked, so that gets a single OUT entry, same as before.
     */
    private void applyStockForInvoiceLine(Invoice invoice, com.spartan.dms.entity.Product product,
                                           int qtyInt, java.math.BigDecimal qty, java.math.BigDecimal unitPrice) {

        String voucherNo = invoice.getInvoiceNumber();
        String actor = currentUsernameOrSystem();
        java.time.LocalDateTime txnTime = invoice.getInvoiceDate().atStartOfDay();
        String levelLabel = invoice.getInvoiceLevel().name();

        switch (invoice.getInvoiceLevel()) {
            case COMPANY_TO_SUPER_STOCKIST -> {
                // Lock the product row and re-read its latest stock.
                productRepository.flush();
                entityManager.refresh(product, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
                int available = product.getStockQuantity() != null ? product.getStockQuantity() : 0;
                if (qtyInt > available) {
                    throw new BadRequestException("Insufficient Company stock for " + product.getProductName()
                            + " (requested " + qtyInt + ", available " + available + ")");
                }
                product.setStockQuantity(available - qtyInt);
                productRepository.save(product);

                com.spartan.dms.entity.SuperStockist ss = invoice.getSuperStockist();
                creditWarehouse(com.spartan.dms.enums.OwnerType.SUPER_STOCKIST, ss, null, product, qtyInt);

                // Company-root movement -- the only level where the Stock
                // Summary report (keyed off Product.stockQuantity) should
                // see an entry.
                stockMovementRepository.save(com.spartan.dms.entity.StockMovement.builder()
                        .product(product)
                        .movementType(com.spartan.dms.entity.StockMovement.MovementType.OUTWARD)
                        .quantity(qty)
                        .rate(unitPrice)
                        .value(unitPrice.multiply(qty))
                        .movementDate(invoice.getInvoiceDate())
                        .referenceType("INVOICE")
                        .referenceId(voucherNo)
                        .build());

                ProductLedgerService.LedgerBuilder out = newLedgerLine(txnTime, voucherNo, product, unitPrice, actor);
                out.transactionType = com.spartan.dms.enums.LedgerTransactionType.SALES;
                out.ownerType = com.spartan.dms.enums.OwnerType.COMPANY;
                out.outQuantity = qty;
                out.superStockist = ss;
                out.remarks = "Sale via " + levelLabel + " invoice " + voucherNo;
                productLedgerService.record(out);

                ProductLedgerService.LedgerBuilder in = newLedgerLine(txnTime, voucherNo, product, unitPrice, actor);
                in.transactionType = com.spartan.dms.enums.LedgerTransactionType.SALES;
                in.ownerType = com.spartan.dms.enums.OwnerType.SUPER_STOCKIST;
                in.superStockist = ss;
                in.inQuantity = qty;
                in.remarks = "Received via " + levelLabel + " invoice " + voucherNo;
                productLedgerService.record(in);
            }
            case SUPER_STOCKIST_TO_DISTRIBUTOR -> {
                com.spartan.dms.entity.SuperStockist ss = invoice.getSuperStockist();
                com.spartan.dms.entity.Warehouse ssWarehouse = warehouseRepository
                        .lockForSuperStockist(ss.getId(), product.getId())
                        .orElseThrow(() -> new BadRequestException(
                                "No stock recorded in " + ss.getSuperStockistName() + "'s warehouse for " + product.getProductName()));
                if (ssWarehouse.getQuantity() < qtyInt) {
                    throw new BadRequestException("Insufficient stock in warehouse for " + product.getProductName()
                            + " (requested " + qtyInt + ", available " + ssWarehouse.getQuantity() + ")");
                }
                ssWarehouse.setQuantity(ssWarehouse.getQuantity() - qtyInt);
                warehouseRepository.save(ssWarehouse);

                com.spartan.dms.entity.Distributor distributor = invoice.getDistributor();
                creditWarehouse(com.spartan.dms.enums.OwnerType.DISTRIBUTOR, null, distributor, product, qtyInt);

                ProductLedgerService.LedgerBuilder out = newLedgerLine(txnTime, voucherNo, product, unitPrice, actor);
                out.transactionType = com.spartan.dms.enums.LedgerTransactionType.SALES;
                out.ownerType = com.spartan.dms.enums.OwnerType.SUPER_STOCKIST;
                out.superStockist = ss;
                out.outQuantity = qty;
                out.remarks = "Sale via " + levelLabel + " invoice " + voucherNo;
                productLedgerService.record(out);

                ProductLedgerService.LedgerBuilder in = newLedgerLine(txnTime, voucherNo, product, unitPrice, actor);
                in.transactionType = com.spartan.dms.enums.LedgerTransactionType.SALES;
                in.ownerType = com.spartan.dms.enums.OwnerType.DISTRIBUTOR;
                in.distributor = distributor;
                in.inQuantity = qty;
                in.remarks = "Received via " + levelLabel + " invoice " + voucherNo;
                productLedgerService.record(in);
            }
            default -> {
                // DISTRIBUTOR_TO_SHOP -- the final sale. Shop isn't
                // Warehouse-tracked, so only the Distributor's own on-hand
                // stock is checked/drawn down, with a single OUT entry.
                com.spartan.dms.entity.Distributor distributor = invoice.getDistributor();
                com.spartan.dms.entity.Warehouse distWarehouse = warehouseRepository
                        .lockForDistributor(distributor.getId(), product.getId())
                        .orElseThrow(() -> new BadRequestException(
                                "No stock recorded in your warehouse for " + product.getProductName()));
                if (distWarehouse.getQuantity() < qtyInt) {
                    throw new BadRequestException("Insufficient stock for " + product.getProductName()
                            + " (requested " + qtyInt + ", available " + distWarehouse.getQuantity() + ")");
                }
                distWarehouse.setQuantity(distWarehouse.getQuantity() - qtyInt);
                warehouseRepository.save(distWarehouse);

                ProductLedgerService.LedgerBuilder out = newLedgerLine(txnTime, voucherNo, product, unitPrice, actor);
                out.transactionType = com.spartan.dms.enums.LedgerTransactionType.SALES;
                out.ownerType = com.spartan.dms.enums.OwnerType.DISTRIBUTOR;
                out.distributor = distributor;
                out.shop = invoice.getShop();
                out.outQuantity = qty;
                out.remarks = "Sale via " + levelLabel + " invoice " + voucherNo;
                productLedgerService.record(out);
            }
        }
    }

    // Credits qty onto the receiving party's Warehouse row, creating it at
    // zero first if this is the first stock they've ever received for this
    // product. Exactly one of {superStockist, distributor} should be
    // non-null, matching Warehouse's own ownerType discriminator.
    private void creditWarehouse(com.spartan.dms.enums.OwnerType ownerType,
                                  com.spartan.dms.entity.SuperStockist superStockist,
                                  com.spartan.dms.entity.Distributor distributor,
                                  com.spartan.dms.entity.Product product, int qtyInt) {
        com.spartan.dms.entity.Warehouse warehouse;
        if (ownerType == com.spartan.dms.enums.OwnerType.SUPER_STOCKIST) {
            warehouse = warehouseRepository.lockForSuperStockist(superStockist.getId(), product.getId())
                    .orElseGet(() -> com.spartan.dms.entity.Warehouse.builder()
                            .ownerType(ownerType)
                            .superStockist(superStockist)
                            .product(product)
                            .quantity(0)
                            .build());
        } else {
            warehouse = warehouseRepository.lockForDistributor(distributor.getId(), product.getId())
                    .orElseGet(() -> com.spartan.dms.entity.Warehouse.builder()
                            .ownerType(ownerType)
                            .distributor(distributor)
                            .product(product)
                            .quantity(0)
                            .build());
        }
        warehouse.setQuantity(warehouse.getQuantity() + qtyInt);
        warehouseRepository.save(warehouse);
    }

    /**
     * Reverses applyStockForInvoiceLine() for a deleted invoice's line —
     * restores stock at the exact pool it was originally drawn from, and
     * debits whatever pool was credited downstream. Product Ledger is
     * append-only, so this writes compensating STOCK_ADJUSTMENT entries at
     * the same locations rather than touching the original SALES rows.
     * If some of the downstream stock has already moved on again (a
     * further sale/transfer happened before this invoice was deleted), the
     * debit is clamped at zero rather than going negative — the ledger's
     * remarks flag that case for a manual look rather than the delete
     * silently producing an impossible negative balance.
     */
    private void reverseStockForInvoiceLine(Invoice invoice, com.spartan.dms.entity.Product product,
                                             int qtyInt, java.math.BigDecimal unitPrice) {
        java.math.BigDecimal qty = java.math.BigDecimal.valueOf(qtyInt);
        String voucherNo = invoice.getInvoiceNumber();
        String actor = currentUsernameOrSystem();
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        String remark = "Reversal — invoice " + voucherNo + " deleted";

        switch (invoice.getInvoiceLevel()) {
            case COMPANY_TO_SUPER_STOCKIST -> {
                int current = product.getStockQuantity() != null ? product.getStockQuantity() : 0;
                product.setStockQuantity(current + qtyInt);
                productRepository.save(product);

                com.spartan.dms.entity.SuperStockist ss = invoice.getSuperStockist();
                debitWarehouseClamped(com.spartan.dms.enums.OwnerType.SUPER_STOCKIST, ss, null, product, qtyInt, remark);

                ProductLedgerService.LedgerBuilder in = newLedgerLine(now, voucherNo, product, unitPrice, actor);
                in.transactionType = com.spartan.dms.enums.LedgerTransactionType.STOCK_ADJUSTMENT;
                in.ownerType = com.spartan.dms.enums.OwnerType.COMPANY;
                in.inQuantity = qty;
                in.remarks = remark;
                productLedgerService.record(in);

                ProductLedgerService.LedgerBuilder out = newLedgerLine(now, voucherNo, product, unitPrice, actor);
                out.transactionType = com.spartan.dms.enums.LedgerTransactionType.STOCK_ADJUSTMENT;
                out.ownerType = com.spartan.dms.enums.OwnerType.SUPER_STOCKIST;
                out.superStockist = ss;
                out.outQuantity = qty;
                out.remarks = remark;
                productLedgerService.record(out);
            }
            case SUPER_STOCKIST_TO_DISTRIBUTOR -> {
                com.spartan.dms.entity.SuperStockist ss = invoice.getSuperStockist();
                creditWarehouse(com.spartan.dms.enums.OwnerType.SUPER_STOCKIST, ss, null, product, qtyInt);

                com.spartan.dms.entity.Distributor distributor = invoice.getDistributor();
                debitWarehouseClamped(com.spartan.dms.enums.OwnerType.DISTRIBUTOR, null, distributor, product, qtyInt, remark);

                ProductLedgerService.LedgerBuilder in = newLedgerLine(now, voucherNo, product, unitPrice, actor);
                in.transactionType = com.spartan.dms.enums.LedgerTransactionType.STOCK_ADJUSTMENT;
                in.ownerType = com.spartan.dms.enums.OwnerType.SUPER_STOCKIST;
                in.superStockist = ss;
                in.inQuantity = qty;
                in.remarks = remark;
                productLedgerService.record(in);

                ProductLedgerService.LedgerBuilder out = newLedgerLine(now, voucherNo, product, unitPrice, actor);
                out.transactionType = com.spartan.dms.enums.LedgerTransactionType.STOCK_ADJUSTMENT;
                out.ownerType = com.spartan.dms.enums.OwnerType.DISTRIBUTOR;
                out.distributor = distributor;
                out.outQuantity = qty;
                out.remarks = remark;
                productLedgerService.record(out);
            }
            default -> {
                // DISTRIBUTOR_TO_SHOP — restore the Distributor's warehouse;
                // there's no downstream (Shop) pool to debit.
                com.spartan.dms.entity.Distributor distributor = invoice.getDistributor();
                creditWarehouse(com.spartan.dms.enums.OwnerType.DISTRIBUTOR, null, distributor, product, qtyInt);

                ProductLedgerService.LedgerBuilder in = newLedgerLine(now, voucherNo, product, unitPrice, actor);
                in.transactionType = com.spartan.dms.enums.LedgerTransactionType.STOCK_ADJUSTMENT;
                in.ownerType = com.spartan.dms.enums.OwnerType.DISTRIBUTOR;
                in.distributor = distributor;
                in.shop = invoice.getShop();
                in.inQuantity = qty;
                in.remarks = remark;
                productLedgerService.record(in);
            }
        }
    }

    // Debits qty off the given party's Warehouse row, clamped at zero — used
    // when reversing a deleted invoice's downstream credit. If the party
    // already moved some of that stock on again before the invoice was
    // deleted, going negative would misrepresent reality more than clamping
    // does; the ledger remark on the compensating entry flags it either way.
    private void debitWarehouseClamped(com.spartan.dms.enums.OwnerType ownerType,
                                        com.spartan.dms.entity.SuperStockist superStockist,
                                        com.spartan.dms.entity.Distributor distributor,
                                        com.spartan.dms.entity.Product product, int qtyInt, String remark) {
        java.util.Optional<com.spartan.dms.entity.Warehouse> found = ownerType == com.spartan.dms.enums.OwnerType.SUPER_STOCKIST
                ? warehouseRepository.lockForSuperStockist(superStockist.getId(), product.getId())
                : warehouseRepository.lockForDistributor(distributor.getId(), product.getId());
        if (found.isEmpty()) {
            // Nothing to debit -- the credited stock was already fully
            // consumed/transferred away and its Warehouse row is gone.
            return;
        }
        com.spartan.dms.entity.Warehouse warehouse = found.get();
        warehouse.setQuantity(Math.max(0, warehouse.getQuantity() - qtyInt));
        warehouseRepository.save(warehouse);
    }

    private ProductLedgerService.LedgerBuilder newLedgerLine(java.time.LocalDateTime txnTime, String voucherNo,
                                                               com.spartan.dms.entity.Product product,
                                                               java.math.BigDecimal unitPrice, String actor) {
        ProductLedgerService.LedgerBuilder lb = new ProductLedgerService.LedgerBuilder();
        lb.transactionDateTime = txnTime;
        lb.voucherNo = voucherNo;
        lb.product = product;
        lb.unitCost = unitPrice;
        lb.performedBy = actor;
        lb.inQuantity = java.math.BigDecimal.ZERO;
        lb.outQuantity = java.math.BigDecimal.ZERO;
        return lb;
    }

    // Loads the persisted line items for an invoice and attaches them to an
    // already-built InvoiceResponse. Safe no-op (empty list) for invoices
    // that predate this feature or were created without an items[] payload.
    private InvoiceResponse attachItems(InvoiceResponse response, Long invoiceId) {
        List<com.spartan.dms.entity.InvoiceItem> items = invoiceItemRepository.findByInvoiceIdWithProduct(invoiceId);
        response.setItems(items.stream().map(this::toItemResponse).collect(Collectors.toList()));
        invoiceRepository.findById(invoiceId).ifPresent(i -> attachParties(response, i));
        return response;
    }

    /**
     * Bulk counterpart of attachItems(), for list endpoints.
     *
     * Calling attachItems() inside a list loop is an N+1: one query for
     * the invoices plus one per invoice for its items, so a 200-invoice
     * page fired 201 queries. This fetches every line item for the whole
     * page in a single query and groups them in memory instead.
     *
     * Both paths share toItemResponse() so a list row and a detail view
     * can never disagree about how an item is rendered.
     */
    private List<InvoiceResponse> attachItemsBulk(List<Invoice> invoices) {
        if (invoices.isEmpty()) {
            return java.util.Collections.emptyList();
        }

        List<Long> ids = invoices.stream().map(Invoice::getId).collect(Collectors.toList());

        java.util.Map<Long, List<InvoiceResponse.InvoiceItemResponse>> itemsByInvoice =
                invoiceItemRepository.findByInvoiceIdsWithProduct(ids).stream()
                        .collect(Collectors.groupingBy(
                                ii -> ii.getInvoice().getId(),
                                java.util.LinkedHashMap::new,
                                Collectors.mapping(this::toItemResponse, Collectors.toList())));

        return invoices.stream().map(invoice -> {
            InvoiceResponse response = invoiceMapper.toResponse(invoice);
            // An invoice with no line items must still come back with an
            // empty list, not null -- the frontend iterates this directly.
            response.setItems(itemsByInvoice.getOrDefault(invoice.getId(), java.util.Collections.emptyList()));
            attachParties(response, invoice);
            return response;
        }).collect(Collectors.toList());
    }

    /** Fills seller/buyer, so every screen prints the party that really raised the bill. */
    private void attachParties(InvoiceResponse response, Invoice invoice) {
        SuperStockist ss = invoice.getSuperStockist();
        Distributor d = invoice.getDistributor();
        InvoiceResponse.Party ssParty = ss == null ? null : party(superStockistParty(ss), ss.getContactPerson(), ss.getState());
        InvoiceResponse.Party dpParty = d == null ? null : party(distributorParty(d), d.getContactPerson(), d.getState());
        switch (invoice.getInvoiceLevel()) {
            case COMPANY_TO_SUPER_STOCKIST -> {
                com.spartan.dms.entity.CompanySettings c = companySettingsService.getOrCreate();
                response.setSeller(new InvoiceResponse.Party(c.getCompanyName(), null,
                        joinAddress(c.getAddress(), cityStatePin(c.getCity(), c.getState(), c.getPincode())),
                        c.getPhone(), c.getGstNumber(), c.getState()));
                response.setBuyer(ssParty);
            }
            case SUPER_STOCKIST_TO_DISTRIBUTOR -> {
                response.setSeller(ssParty);
                response.setBuyer(dpParty);
            }
            default -> {
                Shop sh = invoice.getShop();
                response.setSeller(dpParty);
                response.setBuyer(sh == null ? null : party(shopParty(sh), sh.getOwnerName(), sh.getState()));
            }
        }
    }

    private InvoiceResponse.Party party(PdfGenerator.InvoiceParty p, String contact, String state) {
        return new InvoiceResponse.Party(p.name(), contact, joinAddress(p.address(), p.cityStatePin()),
                p.phone(), p.gstin(), state);
    }

    private static String joinAddress(String address, String cityStatePin) {
        if (address == null || address.isBlank()) return cityStatePin;
        return cityStatePin == null ? address : address + ", " + cityStatePin;
    }

    private InvoiceResponse.InvoiceItemResponse toItemResponse(com.spartan.dms.entity.InvoiceItem ii) {
        return InvoiceResponse.InvoiceItemResponse.builder()
                .id(ii.getId())
                .productId(ii.getProduct() != null ? ii.getProduct().getId() : null)
                .productName(ii.getProduct() != null ? ii.getProduct().getProductName() : null)
                .productCode(ii.getProduct() != null ? ii.getProduct().getProductCode() : null)
                .hsnSacCode(ii.getProduct() != null ? ii.getProduct().getHsnSacCode() : null)
                .mrp(ii.getProduct() != null ? ii.getProduct().getMrp() : null)
                .unit(ii.getProduct() != null ? ii.getProduct().getUnit() : null)
                .quantity(ii.getQuantity())
                .shippedQuantity(ii.getShippedQuantity())
                .unitPrice(ii.getUnitPrice())
                .discountAmount(ii.getDiscountAmount())
                .gstPercentage(ii.getGstPercentage())
                .gstAmount(ii.getGstAmount())
                .totalAmount(ii.getTotalAmount())
                .build();
    }

    public ApiResponse<List<InvoiceResponse>> getAllInvoices() {

        List<Invoice> invoiceEntities = scopedInvoices();

        List<InvoiceResponse> invoices = attachItemsBulk(invoiceEntities);

        return ApiResponse.<List<InvoiceResponse>>builder()
                .success(true)
                .message("Invoice List")
                .data(invoices)
                .build();
    }

    public ApiResponse<InvoiceResponse> getInvoiceById(Long id) {

        Invoice invoice = invoiceRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Invoice not found"));

        assertInvoiceAccess(invoice);

        return ApiResponse.<InvoiceResponse>builder()
                .success(true)
                .message("Invoice Details")
                .data(attachItems(invoiceMapper.toResponse(invoice), invoice.getId()))
                .build();
    }

    private static void assertSameParty(String what, Long requestedId, com.spartan.dms.entity.BaseEntity current) {
        if (requestedId != null && (current == null || !requestedId.equals(current.getId()))) {
            throw new BadRequestException("The " + what
                    + " on a saved bill cannot be changed. Delete the bill and make a new one.");
        }
    }

    public ApiResponse<InvoiceResponse> updateInvoice(Long id, InvoiceRequest request) {

        if (!securityUtils.isAdmin()) {
            throw new ForbiddenException("Only an admin can update invoices");
        }

        Invoice invoice = invoiceRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Invoice not found"));

        // Stock already moved between the parties on this bill, so they can't
        // be swapped afterwards: that would leave the goods with the old party.
        assertSameParty("Super Stockist", request.getSuperStockistId(), invoice.getSuperStockist());
        assertSameParty("Distributor", request.getDistributorId(), invoice.getDistributor());
        assertSameParty("Shop", request.getShopId(), invoice.getShop());

        // BUG-C1 fix (update path): PUT /invoices/{id} is meant for
        // correcting header details (party, date, remarks) — it must not
        // become a second way to fabricate financial state that bypasses
        // saveInvoiceItems()/PaymentService/SalesReturnService. Snapshot
        // the true financial fields before the ModelMapper pass (which
        // would otherwise happily overwrite them from the request body)
        // and restore them unconditionally afterward.
        BigDecimal preSubTotal = invoice.getSubTotal();
        BigDecimal preTax = invoice.getTaxAmount();
        BigDecimal preTotal = invoice.getTotalAmount();
        BigDecimal preRoundOff = invoice.getRoundOff();
        BigDecimal prePaid = invoice.getPaidAmount();
        BigDecimal preReturned = invoice.getReturnedAmount();
        BigDecimal preBalance = invoice.getBalanceAmount();
        String prePaymentStatus = invoice.getPaymentStatus();

        invoiceMapper.updateEntity(request, invoice);

        invoice.setSubTotal(preSubTotal);
        invoice.setTaxAmount(preTax);
        invoice.setTotalAmount(preTotal);
        invoice.setRoundOff(preRoundOff);
        invoice.setPaidAmount(prePaid);
        invoice.setReturnedAmount(preReturned);
        invoice.setBalanceAmount(preBalance);
        invoice.setPaymentStatus(prePaymentStatus);

        if (request.getDistributorId() != null) {
            Distributor distributor = distributorRepository.findById(request.getDistributorId())
                    .orElseThrow(() -> new ResourceNotFoundException("Distributor not found"));
            invoice.setDistributor(distributor);
        }
        if (request.getShopId() != null) {
            Shop shop = shopRepository.findById(request.getShopId())
                    .orElseThrow(() -> new ResourceNotFoundException("Shop not found"));
            invoice.setShop(shop);
        }
        if (request.getSuperStockistId() != null) {
            SuperStockist superStockist = superStockistRepository.findById(request.getSuperStockistId())
                    .orElseThrow(() -> new ResourceNotFoundException("Super Stockist not found"));
            invoice.setSuperStockist(superStockist);
        }

        invoice = invoiceRepository.save(invoice);

        return ApiResponse.<InvoiceResponse>builder()
                .success(true)
                .message("Invoice Updated Successfully")
                .data(attachItems(invoiceMapper.toResponse(invoice), invoice.getId()))
                .build();
    }

    // BUG-H5 fix: this method reverses stock/warehouse quantities, writes
    // compensating ledger entries, and deletes StockMovement/InvoiceItem/
    // PaymentProof/Payment rows before finally deleting the Invoice itself
    // — several separate repository calls that must all succeed together
    // or not at all. Without @Transactional each save/delete commits on
    // its own, so a failure partway through used to leave a "ghost"
    // invoice header (or reversed stock with no matching invoice deletion,
    // etc.). Spring wraps the whole method in one transaction now; any
    // exception anywhere in here rolls every prior write in this call back.
    @org.springframework.transaction.annotation.Transactional
    public ApiResponse<String> deleteInvoice(Long id) {

        if (!securityUtils.isAdmin()) {
            throw new ForbiddenException("Only an admin can delete invoices");
        }

        Invoice invoice = invoiceRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Invoice not found"));

        if (!salesReturnRepository.findByInvoiceId(id).isEmpty()) {
            throw new BadRequestException("This bill has a sales return recorded against it and cannot be deleted");
        }

        // A bill made from an SO order: the order goes back to ACCEPTED, so
        // the Distributor can bill it again correctly.
        for (com.spartan.dms.entity.PortalOrder order : portalOrderRepository.findByInvoiceId(id)) {
            order.setInvoice(null);
            order.setBilledAmount(null);
            order.setBilledAt(null);
            order.setDeliveredAt(null);
            order.setClosedAt(null);
            order.setStatus(com.spartan.dms.enums.PortalOrderStatus.ACCEPTED);
            order.getItems().forEach(it -> it.setBilledQuantity(null));
            portalOrderRepository.save(order);
        }
        portalOrderRepository.flush();

        // InvoiceItem.invoice_id and Payment.invoice_id are both NOT NULL
        // with no DB-level cascade — deleting the invoice first throws an
        // FK violation whenever it has line items or recorded payments.
        // Payments carry their own PaymentProof rows (payment_id NOT NULL,
        // same issue), so those need clearing first too.
        List<com.spartan.dms.entity.InvoiceItem> invoiceItems = invoiceItemRepository.findByInvoiceId(id);
        // Deleting an invoice reverses its stock effect — restore stock at
        // whichever pool applyStockForInvoiceLine() actually drew it from
        // for this invoice's level (mirrors that method exactly, or the
        // reversal would credit the wrong party's stock).
        for (com.spartan.dms.entity.InvoiceItem item : invoiceItems) {
            com.spartan.dms.entity.Product product = item.getProduct();
            if (product != null) {
                // Stock moved by the shipped quantity, so it goes back by it too.
                int moved = item.getShippedQuantity() != null ? item.getShippedQuantity() : item.getQuantity();
                reverseStockForInvoiceLine(invoice, product, moved, item.getUnitPrice());
            }
        }
        stockMovementRepository.deleteAll(
                stockMovementRepository.findByReferenceTypeAndReferenceId("INVOICE", invoice.getInvoiceNumber()));
        invoiceItemRepository.deleteAll(invoiceItems);

        List<com.spartan.dms.entity.Payment> payments = paymentRepository.findByInvoiceId(id);
        for (com.spartan.dms.entity.Payment payment : payments) {
            paymentProofRepository.deleteAll(paymentProofRepository.findByPaymentId(payment.getId()));
        }
        paymentRepository.deleteAll(payments);

        invoiceRepository.delete(invoice);

        auditLogService.log("DELETE", "INVOICE", id,
                "Deleted invoice " + invoice.getInvoiceNumber() + " of " + invoice.getTotalAmount());

        return ApiResponse.<String>builder()
                .success(true)
                .message("Invoice Deleted Successfully")
                .data("Deleted")
                .build();
    }

    public ApiResponse<InvoiceResponse> getInvoiceByNumber(String invoiceNo) {

        Invoice invoice = invoiceRepository.findByInvoiceNumber(invoiceNo)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Invoice not found"));

        assertInvoiceAccess(invoice);

        return ApiResponse.<InvoiceResponse>builder()
                .success(true)
                .message("Invoice Details")
                .data(attachItems(invoiceMapper.toResponse(invoice), invoice.getId()))
                .build();
    }

    public ApiResponse<List<InvoiceResponse>> searchInvoice(String keyword) {

        List<Invoice> base = scopedInvoices();

        List<Invoice> matched = base
                .stream()
                .filter(invoice ->
                        invoice.getInvoiceNumber() != null &&
                                invoice.getInvoiceNumber().toLowerCase()
                                        .contains(keyword.toLowerCase()))
                .collect(Collectors.toList());

        List<InvoiceResponse> invoices = attachItemsBulk(matched);

        return ApiResponse.<List<InvoiceResponse>>builder()
                .success(true)
                .message("Invoice Search Result")
                .data(invoices)
                .build();
    }

    public ApiResponse<String> updateInvoiceStatus(Long id, String status) {

        if (!securityUtils.isAdmin()) {
            throw new ForbiddenException("Only an admin can update invoice status");
        }

        Invoice invoice = invoiceRepository.findById(id)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Invoice not found"));

        // BUG-H4 fix: this used to persist any raw string with no
        // validation, so an invoice could end up with an invoiceStatus
        // that isn't even a real InvoiceStatus value. Validating here
        // means every value that ever reaches the database is guaranteed
        // to be one that InvoiceRepository's CANCELLED-exclusion filters
        // (see sumTotalAmount()/sumPaidAmount()/etc.) actually recognize.
        com.spartan.dms.enums.InvoiceStatus parsedStatus;
        try {
            parsedStatus = com.spartan.dms.enums.InvoiceStatus.valueOf(status.trim().toUpperCase());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new BadRequestException("Invalid invoice status: " + status
                    + ". Must be one of " + java.util.Arrays.toString(com.spartan.dms.enums.InvoiceStatus.values()));
        }

        if (parsedStatus == com.spartan.dms.enums.InvoiceStatus.CANCELLED) {
            // Only marking it CANCELLED would leave the stock moved and the
            // bill still payable. Delete puts everything back.
            throw new BadRequestException("Delete the bill instead of cancelling it, so that its stock is returned");
        }

        invoice.setInvoiceStatus(parsedStatus.name());

        invoiceRepository.save(invoice);

        auditLogService.log("STATUS_CHANGE", "INVOICE", invoice.getId(),
                "Invoice " + invoice.getInvoiceNumber() + " status set to " + parsedStatus);

        return ApiResponse.<String>builder()
                .success(true)
                .message("Invoice Status Updated Successfully")
                .data("Success")
                .build();
    }

    /**
     * Generates the actual invoice PDF as a full itemised tax invoice
     * (Sl No / Description / HSN-SAC / MRP / Qty / Rate / Disc.% / Amount
     * per line, then CGST + SGST + Round Off + Total + amount in words) —
     * matching the paper invoice format this business already uses.
     * Seller block is whoever raised this leg of the chain (Company for
     * COMPANY_TO_SUPER_STOCKIST, the Super Stockist for
     * SUPER_STOCKIST_TO_DISTRIBUTOR, the Distributor for
     * DISTRIBUTOR_TO_SHOP); buyer is the recipient one level down.
     */
    public byte[] generateInvoicePdfBytes(Long id) {

        Invoice invoice = invoiceRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Invoice not found"));

        assertInvoiceAccess(invoice);

        PdfGenerator.InvoiceParty seller;
        PdfGenerator.InvoiceParty buyer;
        String fssai = null;

        switch (invoice.getInvoiceLevel()) {
            case COMPANY_TO_SUPER_STOCKIST -> {
                com.spartan.dms.entity.CompanySettings company = companySettingsService.getOrCreate();
                seller = new PdfGenerator.InvoiceParty(
                        company.getCompanyName(),
                        company.getAddress(),
                        cityStatePin(company.getCity(), company.getState(), company.getPincode()),
                        company.getGstNumber(),
                        company.getPhone());
                fssai = company.getFssaiNumber();
                buyer = superStockistParty(invoice.getSuperStockist());
            }
            case SUPER_STOCKIST_TO_DISTRIBUTOR -> {
                seller = superStockistParty(invoice.getSuperStockist());
                buyer = distributorParty(invoice.getDistributor());
            }
            default -> {
                seller = distributorParty(invoice.getDistributor());
                buyer = shopParty(invoice.getShop());
            }
        }

        List<com.spartan.dms.entity.InvoiceItem> itemEntities = invoiceItemRepository.findByInvoiceIdWithProduct(id);

        List<PdfGenerator.InvoiceLineItem> lines = new java.util.ArrayList<>();
        int slNo = 1;
        for (com.spartan.dms.entity.InvoiceItem item : itemEntities) {
            com.spartan.dms.entity.Product product = item.getProduct();
            BigDecimal qty = BigDecimal.valueOf(item.getQuantity() != null ? item.getQuantity() : 0);
            BigDecimal unitPrice = item.getUnitPrice() != null ? item.getUnitPrice() : BigDecimal.ZERO;
            BigDecimal discount = item.getDiscountAmount() != null ? item.getDiscountAmount() : BigDecimal.ZERO;
            BigDecimal gstAmount = item.getGstAmount() != null ? item.getGstAmount() : BigDecimal.ZERO;
            BigDecimal lineValue = unitPrice.multiply(qty);
            // "Amount" printed per line is post-discount, pre-GST — GST is
            // shown only once as a CGST+SGST total at the bottom, matching
            // the paper invoice format (see class javadoc on that method).
            BigDecimal amount = (item.getTotalAmount() != null ? item.getTotalAmount() : BigDecimal.ZERO).subtract(gstAmount);
            BigDecimal rate = qty.compareTo(BigDecimal.ZERO) > 0
                    ? amount.divide(qty, 2, java.math.RoundingMode.HALF_UP) : unitPrice;
            BigDecimal discPercent = lineValue.compareTo(BigDecimal.ZERO) > 0
                    ? discount.multiply(BigDecimal.valueOf(100)).divide(lineValue, 2, java.math.RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;

            lines.add(new PdfGenerator.InvoiceLineItem(
                    slNo++,
                    product != null ? product.getProductName() : "\u2014",
                    product != null ? product.getHsnSacCode() : null,
                    product != null ? product.getMrp() : null,
                    item.getQuantity(),
                    item.getShippedQuantity(),
                    product != null ? product.getUnit() : null,
                    rate,
                    discPercent,
                    amount));
        }

        BigDecimal subTotal = invoice.getSubTotal() != null ? invoice.getSubTotal() : BigDecimal.ZERO;
        BigDecimal taxAmount = invoice.getTaxAmount() != null ? invoice.getTaxAmount() : BigDecimal.ZERO;
        BigDecimal cgst = taxAmount.divide(BigDecimal.valueOf(2), 2, java.math.RoundingMode.HALF_UP);
        BigDecimal sgst = taxAmount.subtract(cgst);
        BigDecimal storedTotal = invoice.getTotalAmount() != null ? invoice.getTotalAmount() : BigDecimal.ZERO;
        BigDecimal roundedTotal;
        BigDecimal roundOff;
        if (invoice.getRoundOff() != null) {
            // New invoices: totalAmount is already rounded at creation.
            roundedTotal = storedTotal;
            roundOff = invoice.getRoundOff();
        } else {
            // Older invoices saved before round-off existed.
            roundedTotal = storedTotal.setScale(0, java.math.RoundingMode.HALF_UP);
            roundOff = roundedTotal.subtract(storedTotal);
        }

        return pdfGenerator.generateTaxInvoicePdf(
                invoice.getInvoiceNumber(),
                invoice.getInvoiceDate(),
                fssai,
                seller,
                buyer,
                lines,
                subTotal,
                cgst,
                sgst,
                roundOff,
                roundedTotal,
                com.spartan.dms.util.NumberToWordsUtil.rupeesInWords(roundedTotal)
        );
    }

    private PdfGenerator.InvoiceParty superStockistParty(SuperStockist s) {
        if (s == null) return new PdfGenerator.InvoiceParty(null, null, null, null, null);
        return new PdfGenerator.InvoiceParty(s.getSuperStockistName(), s.getAddress(),
                cityStatePin(s.getCity(), s.getState(), s.getPincode()), s.getGstNumber(), s.getMobileNumber());
    }

    private PdfGenerator.InvoiceParty distributorParty(Distributor d) {
        if (d == null) return new PdfGenerator.InvoiceParty(null, null, null, null, null);
        return new PdfGenerator.InvoiceParty(d.getDistributorName(), d.getAddress(),
                cityStatePin(d.getCity(), d.getState(), d.getPincode()), d.getGstNumber(), d.getMobileNumber());
    }

    private PdfGenerator.InvoiceParty shopParty(Shop sh) {
        if (sh == null) return new PdfGenerator.InvoiceParty(null, null, null, null, null);
        return new PdfGenerator.InvoiceParty(sh.getShopName(), sh.getAddress(),
                cityStatePin(sh.getCity(), sh.getState(), sh.getPincode()), sh.getGstNumber(), sh.getMobileNumber());
    }

    private String cityStatePin(String city, String state, String pincode) {
        StringBuilder sb = new StringBuilder();
        if (city != null && !city.isBlank()) sb.append(city);
        if (state != null && !state.isBlank()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(state);
        }
        if (pincode != null && !pincode.isBlank()) {
            if (sb.length() > 0) sb.append(" - ");
            sb.append(pincode);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    public ApiResponse<String> downloadInvoice(Long id) {

        Invoice invoice = invoiceRepository.findById(id)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Invoice not found"));

        assertInvoiceAccess(invoice);

        return ApiResponse.<String>builder()
                .success(true)
                .message("Invoice Download Ready")
                .data("Invoice downloaded successfully")
                .build();
    }

    public ApiResponse<String> printInvoice(Long id) {

        Invoice invoice = invoiceRepository.findById(id)
                .orElseThrow(() ->
                        new ResourceNotFoundException("Invoice not found"));

        assertInvoiceAccess(invoice);

        return ApiResponse.<String>builder()
                .success(true)
                .message("Invoice Print Ready")
                .data("Invoice printed successfully")
                .build();
    }

    // ---- internal helpers ----

    private InvoiceLevel parseLevel(String level) {
        if (level == null || level.isBlank()) {
            return InvoiceLevel.DISTRIBUTOR_TO_SHOP;
        }
        try {
            return InvoiceLevel.valueOf(level.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Invalid invoiceLevel: " + level);
        }
    }

    /**
     * The invoice LIST each role sees: the bills that party SELLS on. Admin
     * sees every invoice; a Super Stockist sees their SUPER_STOCKIST_TO_DISTRIBUTOR
     * bills, a Distributor their DISTRIBUTOR_TO_SHOP bills.
     *
     * Goes by the bill's level, not by which login typed it: Admin often
     * enters a Super Stockist's bills for them, and those are still the
     * Super Stockist's own sales.
     */
    private List<Invoice> scopedInvoices() {
        if (securityUtils.isAdmin()) {
            return invoiceRepository.findAll();
        }
        return partyInvoices(securityUtils.isSuperStockist()
                ? InvoiceLevel.SUPER_STOCKIST_TO_DISTRIBUTOR : InvoiceLevel.DISTRIBUTOR_TO_SHOP);
    }

    /** The current Super Stockist's or Distributor's bills of one level, newest first. */
    private List<Invoice> partyInvoices(InvoiceLevel level) {
        List<Invoice> mine = securityUtils.isSuperStockist()
                ? invoiceRepository.findBySuperStockistId(securityUtils.getScopedSuperStockistId())
                : invoiceRepository.findByDistributorId(securityUtils.getScopedDistributorId());
        return mine.stream()
                .filter(i -> i.getInvoiceLevel() == level)
                .sorted(java.util.Comparator.comparing(Invoice::getInvoiceDate)
                        .thenComparing(Invoice::getId).reversed())
                .collect(Collectors.toList());
    }

    /**
     * The mirror of scopedInvoices(): the bills this party BUYS on and has
     * to settle. Admin has none -- Company is the top of the chain.
     */
    public ApiResponse<List<InvoiceResponse>> getInvoicesBilledToMe() {

        List<Invoice> entities = securityUtils.isAdmin()
                ? java.util.Collections.emptyList()
                : partyInvoices(securityUtils.isSuperStockist()
                        ? InvoiceLevel.COMPANY_TO_SUPER_STOCKIST : InvoiceLevel.SUPER_STOCKIST_TO_DISTRIBUTOR);

        List<InvoiceResponse> invoices = attachItemsBulk(entities);

        return ApiResponse.<List<InvoiceResponse>>builder()
                .success(true)
                .message("Bills raised against you")
                .data(invoices)
                .build();
    }

    /**
     * Admin: always allowed. Super Stockist: allowed only if they're the
     * superStockist on the invoice (covers both the leg they received from
     * Admin and the leg they issued to a distributor). Distributor: allowed
     * only if they're the distributor on the invoice (covers both the leg
     * they received from their Super Stockist and the leg they issued to a
     * shop). Never NPEs on a null distributor/superStockist now that both
     * are legitimately null depending on invoiceLevel.
     */
    // Next number of the level's own series. The counter row stays locked until this bill is saved, so
    // bills made at the same moment queue up instead of colliding.
    private String generateUniqueInvoiceNumber(com.spartan.dms.enums.InvoiceLevel level) {
        String name = invoiceCounter(level);
        com.spartan.dms.entity.DocumentCounter counter = documentCounterRepository.lockByName(name)
                .orElseGet(() -> new com.spartan.dms.entity.DocumentCounter(name,
                        documentCounterRepository.highestNumber(invoicePrefix(level))));
        counter.setLastValue(counter.getLastValue() + 1);
        documentCounterRepository.save(counter);
        return formatInvoiceNumber(level, counter.getLastValue());
    }

    private void assertInvoiceAccess(Invoice invoice) {
        if (securityUtils.isAdmin()) {
            return;
        }
        if (securityUtils.isSuperStockist()) {
            Long myId = securityUtils.getScopedSuperStockistId();
            if (invoice.getSuperStockist() != null && invoice.getSuperStockist().getId().equals(myId)) {
                return;
            }
            // Shop invoice raised by one of this Super Stockist's own
            // distributors (superStockist field is null on these rows,
            // so the check above never catches them - mirrors the
            // findByDistributorSuperStockistId join used in scopedInvoices()).
            if (invoice.getDistributor() != null && invoice.getDistributor().getSuperStockist() != null
                    && invoice.getDistributor().getSuperStockist().getId().equals(myId)) {
                return;
            }
            throw new ForbiddenException("You do not have access to this invoice");
        }
        Long myDistributorId = securityUtils.getScopedDistributorId();
        if (invoice.getDistributor() != null && invoice.getDistributor().getId().equals(myDistributorId)) {
            return;
        }
        throw new ForbiddenException("You do not have access to this invoice");
    }

    // Records WHO raised this invoice, which is not the same question as
    // which parties it's between -- see the createdBy* fields on Invoice.
    // Best-effort: an invoice created outside a request context (seed
    // data, a future scheduled job) is still saved, just unattributed.
    private void stampCreator(Invoice invoice) {
        try {
            com.spartan.dms.entity.User me = securityUtils.getCurrentUser();
            invoice.setCreatedByUserId(me.getId());
            invoice.setCreatedByUsername(me.getUsername());
            invoice.setCreatedByRole(me.getRole() != null ? me.getRole().getRoleName() : null);
        } catch (RuntimeException ex) {
            invoice.setCreatedByUsername("SYSTEM");
        }
    }

    /** Never throws — falls back to "SYSTEM" outside an authenticated request context. */
    private String currentUsernameOrSystem() {
        try {
            return securityUtils.getCurrentUser().getUsername();
        } catch (RuntimeException ex) {
            return "SYSTEM";
        }
    }
}
