package com.spartan.dms.service;

import com.spartan.dms.dto.ApiResponse;
import com.spartan.dms.dto.InvoiceRequest;
import com.spartan.dms.dto.InvoiceResponse;
import com.spartan.dms.entity.*;
import com.spartan.dms.enums.InvoiceLevel;
import com.spartan.dms.enums.PortalOrderStatus;
import com.spartan.dms.exception.BadRequestException;
import com.spartan.dms.exception.ForbiddenException;
import com.spartan.dms.exception.ResourceNotFoundException;
import com.spartan.dms.repository.*;
import com.spartan.dms.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/*
 * Staff portal SO order <-> DMS DP flow.
 *
 *  Portal server  --(X-Portal-Key)-->  receiveFromPortal()   : order DMS ku varum (PENDING)
 *  DP (DMS login)                      accept / reject / bill / deliver
 *  Portal server  --(X-Portal-Key)-->  changesSince()        : status + bill details thirumba
 *
 * DP staff portal la login panna vendaam; ellaam DMS la dhaan.
 */
@Service
@RequiredArgsConstructor
public class PortalOrderService {

    private final PortalOrderRepository orderRepository;
    private final DistributorRepository distributorRepository;
    private final ProductRepository productRepository;
    private final ShopRepository shopRepository;
    private final InvoiceRepository invoiceRepository;
    private final InvoiceItemRepository invoiceItemRepository;
    private final InvoiceService invoiceService;
    private final NotificationService notificationService;
    private final AuditLogService auditLogService;
    private final SecurityUtils securityUtils;
    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final ProductLedgerRepository productLedgerRepository;
    private final com.spartan.dms.util.FileUploadUtil fileUploadUtil;

    // ------------------------------------------------------------------
    // Request / response shapes
    // ------------------------------------------------------------------

    /** Portal anuppura order. distributorId (DMS id) or distributorMobile — onnu podhum. */
    public record PortalOrderPush(
            String portalOrderId,
            Long distributorId,
            String distributorMobile,
            String portalShopId,
            String shopName,
            String shopOwner,
            String shopMobile,
            String shopAddress,
            String soCode,
            String soName,
            String soMobile,
            LocalDate orderDate,
            BigDecimal orderTotal,
            String remarks,
            List<PushItem> items) {}

    public record PushItem(Long productId, String productCode, String productName,
                           Integer quantity, BigDecimal unitPrice) {}

    /** DP bill podumbodhu: ovvoru line ku product + qty (0 = andha line bill illa). */
    public record BillRequest(Long shopId, String note, List<BillLine> lines) {}

    public record BillLine(Long itemId, Long productId, Integer quantity) {}

    /** Bill la actual-aa potta lines (DMS price + GST). */
    public record InvoiceLineView(String productName, Integer quantity, BigDecimal unitPrice,
                                  BigDecimal gstPercentage, BigDecimal totalAmount) {}

    public record ItemView(Long id, Long productId, String productCode, String productName,
                           Integer quantity, BigDecimal unitPrice, Integer billedQuantity) {}

    public record OrderView(
            Long id, String portalOrderId, String status,
            Long distributorId, String distributorName, String distributorMobile,
            Long shopId, String portalShopId, String shopName, String shopOwner, String shopMobile, String shopAddress,
            String soCode, String soName, String soMobile,
            LocalDate orderDate, BigDecimal orderTotal, String remarks, String dpNote,
            Long invoiceId, String invoiceNumber, LocalDate invoiceDate,
            BigDecimal billedAmount, BigDecimal paidAmount, BigDecimal returnedAmount, BigDecimal balanceAmount,
            String paymentStatus, String invoiceStatus, List<InvoiceLineView> invoiceItems,
            LocalDateTime createdAt, LocalDateTime acceptedAt, LocalDateTime billedAt,
            LocalDateTime deliveredAt, LocalDateTime closedAt, LocalDateTime updatedAt,
            List<ItemView> items,
            boolean hasBillPhoto, String billPhotoBy, LocalDateTime billPhotoAt) {}

    public record DistributorView(Long id, String distributorName, String contactPerson, String mobileNumber,
                                  String city, String district, String address, Boolean active,
                                  Long superStockistId, String superStockistName, LocalDateTime updatedAt) {}

    public record ProductView(Long id, String productCode, String productName, String unit,
                              BigDecimal mrp, BigDecimal sellingPrice, BigDecimal distributorPrice,
                              BigDecimal gstPercentage, Boolean active) {}

    public record PrimaryBill(Long invoiceId, String invoiceNumber, LocalDate invoiceDate,
                              Long distributorId, String distributorName, String distributorMobile,
                              Long superStockistId, String superStockistName,
                              BigDecimal totalAmount, String invoiceStatus, LocalDateTime updatedAt) {}

    // ------------------------------------------------------------------
    // Portal server side (service key)
    // ------------------------------------------------------------------

    @Transactional
    public ApiResponse<OrderView> receiveFromPortal(PortalOrderPush p) {
        if (p == null || isBlank(p.portalOrderId())) {
            throw new BadRequestException("portalOrderId is required");
        }
        if (isBlank(p.shopName())) {
            throw new BadRequestException("shopName is required");
        }
        if (p.items() == null || p.items().isEmpty()) {
            throw new BadRequestException("Order has no items");
        }

        Optional<PortalOrder> existing = orderRepository.findByPortalOrderId(p.portalOrderId().trim());
        if (existing.isPresent()) {
            PortalOrder o = existing.get();
            // DP innum thodalanaa (PENDING) SO edit pannina items maathalaam; illanaa apdiye.
            if (o.getStatus() == PortalOrderStatus.PENDING) {
                Distributor before = o.getDistributor();
                fillFromPush(o, p);
                o = orderRepository.save(o);
                if (before != null && !before.getId().equals(o.getDistributor().getId())) {
                    notifyMoved(o, before);
                }
                return ok("Order updated", toView(o));
            }
            return ok("Order already in DMS (" + o.getStatus() + ") — not changed", toView(o));
        }

        PortalOrder o = PortalOrder.builder()
                .portalOrderId(p.portalOrderId().trim())
                .status(PortalOrderStatus.PENDING)
                .build();
        fillFromPush(o, p);
        o = orderRepository.save(o);

        notificationService.notify(SecurityUtils.ROLE_DISTRIBUTOR, o.getDistributor().getId(),
                "New SO order",
                "New order from " + nz(o.getSoName(), "SO") + " for " + o.getShopName()
                        + " (" + o.getItems().size() + " items). Open SO Orders to accept.",
                "ORDER", o.getId());
        auditLogService.logAs("CREATE", "PORTAL_ORDER", o.getId(), "staff-portal", "PORTAL",
                "SO order " + o.getPortalOrderId() + " received from staff portal");
        return ok("Order received", toView(o));
    }

    /** Portal la shop oda DP maarinadhaala order vera DP ku pochu: rendu DP kum theriyanum. */
    private void notifyMoved(PortalOrder o, Distributor before) {
        notificationService.notify(SecurityUtils.ROLE_DISTRIBUTOR, o.getDistributor().getId(),
                "New SO order",
                "New order from " + nz(o.getSoName(), "SO") + " for " + o.getShopName()
                        + " (" + o.getItems().size() + " items). Open SO Orders to accept.",
                "ORDER", o.getId());
        notificationService.notify(SecurityUtils.ROLE_DISTRIBUTOR, before.getId(),
                "SO order moved", o.getShopName() + " order was moved to another Distributor from the staff portal.",
                "ORDER", o.getId());
        auditLogService.logAs("UPDATE", "PORTAL_ORDER", o.getId(), "staff-portal", "PORTAL",
                "SO order " + o.getPortalOrderId() + " moved from " + before.getDistributorName()
                        + " to " + o.getDistributor().getDistributorName());
    }

    /** Portal la shop oda DP maarinadhu. distributorId = DMS id. */
    public record ShopDistributor(String portalShopId, String shopMobile, Long distributorId) {}

    /**
     * Portal la Admin / SO shop oda DP ah maathunaa DMS shop um andha DP ku maarum.
     * DMS la illaadha shop ah create pannaadhu (bill podumbodhu thaane create aagum).
     */
    @Transactional
    public ApiResponse<Map<String, Object>> moveShops(List<ShopDistributor> list) {
        int moved = 0, same = 0, skipped = 0;
        for (ShopDistributor l : list == null ? List.<ShopDistributor>of() : list) {
            Shop s = l == null || l.distributorId() == null ? null : findPortalShop(l.portalShopId(), digits10(l.shopMobile()));
            Distributor to = s == null ? null : distributorRepository.findById(l.distributorId()).orElse(null);
            if (to == null) { skipped++; continue; }
            Distributor from = s.getDistributor();
            if (from != null && from.getId().equals(to.getId())) { same++; continue; }
            s.setDistributor(to);
            shopRepository.save(s);
            auditLogService.logAs("UPDATE", "SHOP", s.getId(), "staff-portal", "PORTAL",
                    "Shop " + s.getShopName() + " moved from " + (from == null ? "—" : from.getDistributorName())
                            + " to " + to.getDistributorName());
            moved++;
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("moved", moved);
        r.put("same", same);
        r.put("skipped", skipped);
        return ok("OK", r);
    }

    private static final String SHOP_LIST_TAG = "From staff portal shop list (";

    /** Portal shop id (remarks la irukkum) -> illana mobile. Orey mobile vera portal shop odadhunaa thodaadhu. */
    private Shop findPortalShop(String portalShopId, String mobile) {
        if (!isBlank(portalShopId)) {
            List<Shop> byId = shopRepository.findByRemarksContaining(SHOP_LIST_TAG + portalShopId.trim() + ",");
            if (byId.size() == 1) return byId.get(0);
        }
        if (mobile == null) return null;
        Shop s = shopRepository.findFirstByMobileNumber(mobile).orElse(null);
        return s != null && s.getRemarks() != null && s.getRemarks().contains(SHOP_LIST_TAG) ? null : s;
    }

    /** SO / Admin portal la cancel panna. Bill pottaachunaa cancel panna mudiyaadhu. */
    @Transactional
    public ApiResponse<OrderView> cancelFromPortal(String portalOrderId, String reason) {
        PortalOrder o = orderRepository.findByPortalOrderId(portalOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found in DMS"));
        if (o.getStatus() == PortalOrderStatus.BILLED || o.getStatus() == PortalOrderStatus.DELIVERED) {
            throw new BadRequestException("DP already billed this order — ask the DP to cancel the bill in DMS");
        }
        if (o.getStatus() != PortalOrderStatus.CANCELLED) {
            o.setStatus(PortalOrderStatus.CANCELLED);
            o.setDpNote(isBlank(reason) ? "Cancelled from staff portal" : reason.trim());
            o.setClosedAt(LocalDateTime.now());
            o = orderRepository.save(o);
            auditLogService.logAs("UPDATE", "PORTAL_ORDER", o.getId(), "staff-portal", "PORTAL",
                    "SO order " + o.getPortalOrderId() + " cancelled from staff portal");
            notificationService.notify(SecurityUtils.ROLE_DISTRIBUTOR, o.getDistributor().getId(),
                    "SO order cancelled", o.getShopName() + " order was cancelled from the staff portal.",
                    "ORDER", o.getId());
        }
        return ok("Order cancelled", toView(o));
    }

    @Transactional(readOnly = true)
    public ApiResponse<List<OrderView>> changesSince(LocalDateTime since) {
        LocalDateTime s = since != null ? since : LocalDateTime.of(2000, 1, 1, 0, 0);
        List<OrderView> list = orderRepository.findChangedSince(s).stream().map(this::toView).toList();
        return ok("OK", list);
    }

    @Transactional(readOnly = true)
    public ApiResponse<List<OrderView>> byPortalIds(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return ok("OK", List.of());
        return ok("OK", orderRepository.findByPortalOrderIdIn(ids).stream().map(this::toView).toList());
    }

    @Transactional(readOnly = true)
    public ApiResponse<List<DistributorView>> distributorsForPortal() {
        List<DistributorView> list = distributorRepository.findAll().stream()
                .sorted(Comparator.comparing(Distributor::getId))
                .map(d -> new DistributorView(d.getId(), d.getDistributorName(), d.getContactPerson(),
                        d.getMobileNumber(), d.getCity(), d.getDistrict(), d.getAddress(), d.getActive(),
                        d.getSuperStockist() != null ? d.getSuperStockist().getId() : null,
                        d.getSuperStockist() != null ? d.getSuperStockist().getSuperStockistName() : null,
                        d.getUpdatedAt()))
                .toList();
        return ok("OK", list);
    }

    @Transactional(readOnly = true)
    public ApiResponse<List<ProductView>> productsForPortal() {
        List<ProductView> list = productRepository.findAll().stream()
                .filter(p -> !Boolean.FALSE.equals(p.getActive()))
                .sorted(Comparator.comparing(Product::getProductName, String.CASE_INSENSITIVE_ORDER))
                .map(p -> new ProductView(p.getId(), p.getProductCode(), p.getProductName(), p.getUnit(),
                        p.getMrp(), p.getSellingPrice(), p.getDistributorPrice(), p.getGstPercentage(), p.getActive()))
                .toList();
        return ok("OK", list);
    }

    /** SS -> DP bills (Primary) changed after 'since'. */
    @Transactional(readOnly = true)
    public ApiResponse<List<PrimaryBill>> primarySince(LocalDateTime since) {
        LocalDateTime s = since != null ? since : LocalDateTime.of(2000, 1, 1, 0, 0);
        List<PrimaryBill> list = invoiceRepository
                .findByInvoiceLevelAndUpdatedAtAfterOrderByUpdatedAtAsc(InvoiceLevel.SUPER_STOCKIST_TO_DISTRIBUTOR, s)
                .stream()
                .map(i -> new PrimaryBill(i.getId(), i.getInvoiceNumber(), i.getInvoiceDate(),
                        i.getDistributor() != null ? i.getDistributor().getId() : null,
                        i.getDistributor() != null ? i.getDistributor().getDistributorName() : null,
                        i.getDistributor() != null ? i.getDistributor().getMobileNumber() : null,
                        i.getSuperStockist() != null ? i.getSuperStockist().getId() : null,
                        i.getSuperStockist() != null ? i.getSuperStockist().getSuperStockistName() : null,
                        i.getTotalAmount(), i.getInvoiceStatus(), i.getUpdatedAt()))
                .toList();
        return ok("OK", list);
    }

    /** One DP + product + voucher: net pieces received from the SS side (minus = returned to SS). */
    public record DpStockRow(Long distributorId, LocalDate date, Long productId, String productName,
                             BigDecimal quantity, String voucherNo) {}

    /**
     * DP ku vandha stock (SS -> DP bill, stock transfer; SS ku return = minus), 'from' naal la irundhu DMS la potta entries mattum.
     * Bill delete / edit aanaa andha bill number la ye kazhichidum, so net 0 aana bill varaadhu.
     * DP -> shop bill inga varaadhu: portal la SO order ey stock ah kuraikkum.
     */
    @Transactional(readOnly = true)
    public ApiResponse<List<DpStockRow>> dpStockSince(LocalDate from) {
        if (from == null) throw new BadRequestException("from is required");
        Map<String, List<ProductLedger>> byVoucher = new LinkedHashMap<>();
        for (ProductLedger l : productLedgerRepository.findDistributorReceiptsSince(from.atStartOfDay())) {
            byVoucher.computeIfAbsent(l.getDistributor().getId() + "|" + l.getProduct().getId() + "|" + l.getVoucherNo(),
                    k -> new ArrayList<>()).add(l);
        }
        List<DpStockRow> out = new ArrayList<>();
        for (List<ProductLedger> rows : byVoucher.values()) {
            // 'from' ku munnaadi potta bill ah ippo delete pannaa reversal mattum varum -> portal la andha bill eh illa
            if (rows.get(0).getTransactionType() == com.spartan.dms.enums.LedgerTransactionType.STOCK_ADJUSTMENT) continue;
            BigDecimal net = BigDecimal.ZERO;
            for (ProductLedger l : rows) net = net.add(l.getInQuantity()).subtract(l.getOutQuantity());
            if (net.signum() == 0) continue;
            // kadaisiya potta bill oda date (reversal date illa)
            LocalDate date = from;
            for (ProductLedger l : rows) {
                if (l.getTransactionType() != com.spartan.dms.enums.LedgerTransactionType.STOCK_ADJUSTMENT) {
                    date = l.getTransactionDateTime().toLocalDate();
                }
            }
            ProductLedger f = rows.get(0);
            out.add(new DpStockRow(f.getDistributor().getId(), date.isBefore(from) ? from : date,
                    f.getProduct().getId(), f.getProduct().getProductName(), net, f.getVoucherNo()));
        }
        return ok("OK", out);
    }

    /** Staff portal DP login -> DMS login (adhe password). passwordHash = portal BCrypt hash. */
    public record DpLogin(Long distributorId, String mobile, String name, String passwordHash) {}

    /**
     * Portal la DP ku irundha login ah DMS la create / update pannum, so DP adhe
     * mobile + password la DMS la login pannalaam.
     *  - DP ku DMS login illana -> create (username = 10 digit mobile)
     *  - DMS login portal la irundhu vandhadhu ({portal}...) & portal password maarirundhaa -> update
     *  - DP DMS la password maathirundhaa / Admin create pannadhu -> thodaadhu
     */
    @Transactional
    public ApiResponse<Map<String, Object>> syncDpLogins(List<DpLogin> list) {
        int created = 0, updated = 0, skipped = 0;
        List<String> notes = new ArrayList<>();
        Role role = roleRepository.findByRoleName(SecurityUtils.ROLE_DISTRIBUTOR).orElse(null);
        if (role == null || list == null) return ok("No DISTRIBUTOR role", Map.<String, Object>of("created", 0, "updated", 0, "skipped", 0));
        for (DpLogin l : list) {
            if (l == null || isBlank(l.passwordHash()) || !l.passwordHash().startsWith("$2")) { skipped++; notes.add((l == null ? "?" : l.mobile()) + ": no portal password"); continue; }
            Distributor d;
            try {
                d = findDistributor(l.distributorId(), l.mobile());
            } catch (RuntimeException e) { skipped++; notes.add(l.mobile() + ": " + e.getMessage()); continue; }
            String stored = com.spartan.dms.security.PortalCompatiblePasswordEncoder.PORTAL_PREFIX + l.passwordHash();
            List<User> users = userRepository.findByDistributorId(d.getId());
            if (!users.isEmpty()) {
                User u = users.get(0);
                if (u.getPassword() != null
                        && u.getPassword().startsWith(com.spartan.dms.security.PortalCompatiblePasswordEncoder.PORTAL_PREFIX)
                        && !u.getPassword().equals(stored)) {
                    u.setPassword(stored);
                    userRepository.save(u);
                    updated++;
                } else {
                    skipped++;
                    notes.add(l.mobile() + ": DMS login already exists (username " + u.getUsername()
                            + (u.getPassword() != null && u.getPassword().startsWith(com.spartan.dms.security.PortalCompatiblePasswordEncoder.PORTAL_PREFIX)
                               ? ", portal password" : ", own DMS password") + ")");
                }
                continue;
            }
            String mob = digits10(d.getMobileNumber());
            if (mob == null) mob = digits10(l.mobile());
            if (mob == null) { skipped++; notes.add(l.mobile() + ": no 10-digit mobile"); continue; }
            if (userRepository.existsByUsername(mob) || userRepository.existsByMobileNumber(mob)) {
                skipped++; notes.add(mob + ": another DMS login already uses this mobile"); continue;
            }
            User u = User.builder()
                    .fullName(!isBlank(d.getContactPerson()) ? d.getContactPerson() : nz(l.name(), d.getDistributorName()))
                    .username(mob)
                    .mobileNumber(mob)
                    .password(stored)
                    .role(role)
                    .distributor(d)
                    .active(true)
                    .approvalStatus(com.spartan.dms.enums.ApprovalStatus.APPROVED)
                    .failedLoginAttempts(0)
                    .build();
            userRepository.save(u);
            auditLogService.logAs("CREATE", "USER", u.getId(), "staff-portal", "PORTAL",
                    "DP login copied from staff portal for " + d.getDistributorName());
            created++;
            notes.add(mob + ": created");
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("created", created);
        r.put("updated", updated);
        r.put("skipped", skipped);
        r.put("notes", notes);
        return ok("OK", r);
    }

    // ------------------------------------------------------------------
    // DP / Admin side (DMS login)
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public ApiResponse<List<OrderView>> listForCurrentUser(String status) {
        List<PortalOrder> list;
        if (securityUtils.isAdmin()) {
            list = orderRepository.findAllByOrderByIdDesc();
        } else if (securityUtils.isDistributor()) {
            list = orderRepository.findByDistributorIdOrderByIdDesc(securityUtils.getScopedDistributorId());
        } else {
            throw new ForbiddenException("SO orders are only for Distributor and Admin logins");
        }
        if (!isBlank(status) && !"ALL".equalsIgnoreCase(status)) {
            PortalOrderStatus st = parseStatus(status);
            list = list.stream().filter(o -> o.getStatus() == st).toList();
        }
        return ok("OK", list.stream().map(this::toView).toList());
    }

    @Transactional(readOnly = true)
    public ApiResponse<OrderView> get(Long id) {
        return ok("OK", toView(loadForCurrentUser(id)));
    }

    @Transactional
    public ApiResponse<OrderView> accept(Long id, String note) {
        PortalOrder o = loadForCurrentUser(id);
        requireStatus(o, PortalOrderStatus.PENDING);
        o.setStatus(PortalOrderStatus.ACCEPTED);
        o.setAcceptedAt(LocalDateTime.now());
        if (!isBlank(note)) o.setDpNote(note.trim());
        o = orderRepository.save(o);
        auditLogService.log("UPDATE", "PORTAL_ORDER", o.getId(), "Accepted SO order " + o.getPortalOrderId());
        return ok("Order accepted", toView(o));
    }

    /** Thappa Accept pannitta: ACCEPTED -> PENDING (bill podaadha varaikkum mattum). */
    @Transactional
    public ApiResponse<OrderView> undoAccept(Long id) {
        PortalOrder o = loadForCurrentUser(id);
        requireStatus(o, PortalOrderStatus.ACCEPTED);
        o.setStatus(PortalOrderStatus.PENDING);
        o.setAcceptedAt(null);
        o.setDpNote(null);
        o = orderRepository.save(o);
        auditLogService.log("UPDATE", "PORTAL_ORDER", o.getId(), "Undo accept — SO order " + o.getPortalOrderId() + " back to Pending");
        return ok("Accept undone — order is Pending again", toView(o));
    }

    @Transactional
    public ApiResponse<OrderView> reject(Long id, String reason) {
        PortalOrder o = loadForCurrentUser(id);
        if (o.getStatus() != PortalOrderStatus.PENDING && o.getStatus() != PortalOrderStatus.ACCEPTED) {
            throw new BadRequestException("Only a Pending or Accepted order can be rejected (now " + o.getStatus() + ")");
        }
        if (isBlank(reason)) {
            throw new BadRequestException("Please give a reason for rejecting — the SO will see it");
        }
        o.setStatus(PortalOrderStatus.REJECTED);
        o.setDpNote(reason.trim());
        o.setClosedAt(LocalDateTime.now());
        o = orderRepository.save(o);
        auditLogService.log("UPDATE", "PORTAL_ORDER", o.getId(), "Rejected SO order " + o.getPortalOrderId());
        return ok("Order rejected", toView(o));
    }

    /**
     * DP bill: normal DMS Distributor -> Shop invoice create aagum (stock, price,
     * GST ellaam DMS rules padi). DP qty kuraikkalaam; 0 potta line bill la varaadhu.
     */
    @Transactional
    public ApiResponse<OrderView> bill(Long id, BillRequest req) {
        PortalOrder o = loadForCurrentUser(id);
        if (o.getStatus() != PortalOrderStatus.PENDING && o.getStatus() != PortalOrderStatus.ACCEPTED) {
            throw new BadRequestException("This order is already " + o.getStatus());
        }
        if (req == null || req.lines() == null || req.lines().isEmpty()) {
            throw new BadRequestException("Nothing to bill");
        }

        Map<Long, PortalOrderItem> byId = new HashMap<>();
        o.getItems().forEach(it -> byId.put(it.getId(), it));

        List<InvoiceRequest.InvoiceItemRequest> invItems = new ArrayList<>();
        for (BillLine line : req.lines()) {
            PortalOrderItem it = line.itemId() != null ? byId.get(line.itemId()) : null;
            if (line.itemId() != null && it == null) {
                throw new BadRequestException("Item " + line.itemId() + " is not in this order");
            }
            int qty = line.quantity() == null ? 0 : line.quantity();
            if (qty < 0) throw new BadRequestException("Quantity cannot be negative");
            if (it != null) it.setBilledQuantity(qty);
            if (qty == 0) continue;

            Long productId = line.productId() != null ? line.productId()
                    : (it != null && it.getProduct() != null ? it.getProduct().getId() : null);
            if (productId == null) {
                throw new BadRequestException("Select the DMS product for \""
                        + (it != null ? it.getProductName() : "new line") + "\"");
            }
            Product product = productRepository.findById(productId)
                    .orElseThrow(() -> new ResourceNotFoundException("Product " + productId + " not found"));
            if (it != null) it.setProduct(product);
            invItems.add(InvoiceRequest.InvoiceItemRequest.builder()
                    .productId(product.getId())
                    .quantity(qty)
                    .build());
        }
        // Lines the DP didn't send at all = not billed.
        Set<Long> sent = new HashSet<>();
        req.lines().forEach(l -> { if (l.itemId() != null) sent.add(l.itemId()); });
        o.getItems().forEach(it -> { if (!sent.contains(it.getId())) it.setBilledQuantity(0); });

        if (invItems.isEmpty()) {
            throw new BadRequestException("All quantities are 0 — reject the order instead of billing it");
        }

        Shop shop = resolveShop(o, req.shopId());
        o.setShop(shop);

        InvoiceRequest ir = InvoiceRequest.builder()
                .invoiceLevel(InvoiceLevel.DISTRIBUTOR_TO_SHOP.name())
                .distributorId(o.getDistributor().getId())
                .shopId(shop.getId())
                .invoiceDate(LocalDate.now())
                .remarks(trimTo("SO order " + o.getPortalOrderId()
                        + (isBlank(o.getSoName()) ? "" : " by " + o.getSoName())
                        + (isBlank(req.note()) ? "" : " — " + req.note().trim()), 500))
                .items(invItems)
                .build();
        InvoiceResponse inv = invoiceService.createInvoice(ir).getData();
        Invoice invoice = invoiceRepository.findById(inv.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Invoice not found after create"));

        o.setInvoice(invoice);
        o.setBilledAmount(invoice.getTotalAmount());
        o.setStatus(PortalOrderStatus.BILLED);
        if (o.getAcceptedAt() == null) o.setAcceptedAt(LocalDateTime.now());
        o.setBilledAt(LocalDateTime.now());
        if (!isBlank(req.note())) o.setDpNote(req.note().trim());
        o = orderRepository.save(o);
        auditLogService.log("UPDATE", "PORTAL_ORDER", o.getId(),
                "Billed SO order " + o.getPortalOrderId() + " as invoice " + invoice.getInvoiceNumber());
        return ok("Bill created: " + invoice.getInvoiceNumber(), toView(o));
    }

    private static final List<String> BILL_PHOTO_TYPES =
            List.of("image/jpeg", "image/jpg", "image/png", "image/webp", "application/pdf");
    private static final long BILL_PHOTO_MAX_BYTES = 5L * 1024 * 1024;

    public record BillPhoto(byte[] bytes, String fileName, String contentType) {}

    /**
     * Bill photo (proof). Status / stock maaraadhu: bill() dhaan bill podum.
     * Thirumba upload pannaa pudhu photo kaattum; pazhaya file disk la irukkum (path audit log la).
     */
    @Transactional
    public ApiResponse<OrderView> uploadBillPhoto(Long id, MultipartFile file) {
        PortalOrder o = loadForCurrentUser(id);
        if (o.getStatus() == PortalOrderStatus.REJECTED || o.getStatus() == PortalOrderStatus.CANCELLED) {
            throw new BadRequestException("This order is " + o.getStatus() + " — a bill photo cannot be added");
        }
        var stored = fileUploadUtil.uploadFile(file, "billphotos", BILL_PHOTO_TYPES, BILL_PHOTO_MAX_BYTES);
        String old = o.getBillPhotoPath();
        String name = trimTo(file.getOriginalFilename(), 150);
        User u = securityUtils.getCurrentUser();
        o.setBillPhotoPath(stored.relativePath());
        o.setBillPhotoName(name != null ? name : "bill-photo");
        o.setBillPhotoType(file.getContentType());
        o.setBillPhotoBy(trimTo(nz(u.getFullName(), u.getUsername()), 100));
        o.setBillPhotoAt(LocalDateTime.now());
        o = orderRepository.save(o);
        auditLogService.log("UPDATE", "PORTAL_ORDER", o.getId(), "Bill photo "
                + (old == null ? "added" : "replaced (old: " + old + ")") + " for SO order " + o.getPortalOrderId());
        return ok("Bill photo saved", toView(o));
    }

    @Transactional(readOnly = true)
    public BillPhoto billPhoto(Long id) {
        PortalOrder o = loadForCurrentUser(id);
        if (o.getBillPhotoPath() == null) throw new ResourceNotFoundException("No bill photo for this order");
        try {
            return new BillPhoto(java.nio.file.Files.readAllBytes(fileUploadUtil.getFile(o.getBillPhotoPath())),
                    o.getBillPhotoName(), o.getBillPhotoType());
        } catch (java.io.IOException e) {
            throw new ResourceNotFoundException("Bill photo file is missing from storage");
        }
    }

    @Transactional
    public ApiResponse<OrderView> deliver(Long id) {
        PortalOrder o = loadForCurrentUser(id);
        requireStatus(o, PortalOrderStatus.BILLED);
        o.setStatus(PortalOrderStatus.DELIVERED);
        o.setDeliveredAt(LocalDateTime.now());
        o.setClosedAt(LocalDateTime.now());
        o = orderRepository.save(o);
        auditLogService.log("UPDATE", "PORTAL_ORDER", o.getId(), "Delivered SO order " + o.getPortalOrderId());
        return ok("Marked delivered", toView(o));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void fillFromPush(PortalOrder o, PortalOrderPush p) {
        Distributor d = findDistributor(p.distributorId(), p.distributorMobile());
        o.setDistributor(d);
        // DP maarunaa pazhaya DP oda shop link vendaam (bill thappaana DP shop ku poidum)
        if (o.getShop() != null && (o.getShop().getDistributor() == null
                || !o.getShop().getDistributor().getId().equals(d.getId()))) {
            o.setShop(null);
        }
        o.setPortalShopId(trimTo(p.portalShopId(), 80));
        o.setShopName(trimTo(p.shopName(), 150));
        o.setShopOwner(trimTo(p.shopOwner(), 100));
        o.setShopMobile(digits10(p.shopMobile()));
        o.setShopAddress(trimTo(p.shopAddress(), 255));
        o.setSoCode(trimTo(p.soCode(), 40));
        o.setSoName(trimTo(p.soName(), 100));
        o.setSoMobile(digits10(p.soMobile()));
        o.setOrderDate(p.orderDate() != null ? p.orderDate() : LocalDate.now());
        o.setRemarks(trimTo(p.remarks(), 500));

        o.getItems().clear();
        BigDecimal total = BigDecimal.ZERO;
        for (PushItem pi : p.items()) {
            if (pi == null || pi.quantity() == null || pi.quantity() <= 0) continue;
            Product product = matchProduct(pi);
            String name = !isBlank(pi.productName()) ? pi.productName()
                    : (product != null ? product.getProductName() : null);
            if (isBlank(name)) throw new BadRequestException("Every item needs a productName or a DMS productId");
            PortalOrderItem it = PortalOrderItem.builder()
                    .order(o)
                    .product(product)
                    .productName(trimTo(name, 150))
                    .quantity(pi.quantity())
                    .unitPrice(pi.unitPrice())
                    .build();
            o.getItems().add(it);
            if (pi.unitPrice() != null) total = total.add(pi.unitPrice().multiply(BigDecimal.valueOf(pi.quantity())));
        }
        if (o.getItems().isEmpty()) throw new BadRequestException("Order has no items with quantity");
        o.setOrderTotal(p.orderTotal() != null ? p.orderTotal() : total);

        // Shop already DMS la irundhaa ippove link pannidalaam.
        if (o.getShop() == null && o.getShopMobile() != null) {
            shopRepository.findFirstByMobileNumber(o.getShopMobile())
                    .filter(s -> s.getDistributor() != null && s.getDistributor().getId().equals(d.getId()))
                    .ifPresent(o::setShop);
        }
    }

    private Distributor findDistributor(Long id, String mobile) {
        if (id != null) {
            return distributorRepository.findById(id)
                    .orElseThrow(() -> new ResourceNotFoundException("Distributor " + id + " not found in DMS"));
        }
        String m = digits10(mobile);
        if (m == null) throw new BadRequestException("distributorId or distributorMobile is required");
        for (String v : List.of(m, "+91" + m, "91" + m, "0" + m, "+91 " + m)) {
            Optional<Distributor> d = distributorRepository.findByMobileNumber(v);
            if (d.isPresent()) return d.get();
        }
        throw new ResourceNotFoundException("No DMS Distributor with mobile " + m + ". Add the DP in DMS first.");
    }

    private Product matchProduct(PushItem pi) {
        if (pi.productId() != null) {
            Optional<Product> p = productRepository.findById(pi.productId());
            if (p.isPresent()) return p.get();
        }
        if (!isBlank(pi.productCode())) {
            Optional<Product> p = productRepository.findByProductCode(pi.productCode().trim());
            if (p.isPresent()) return p.get();
        }
        if (!isBlank(pi.productName())) {
            String n = pi.productName().trim();
            List<Product> same = productRepository.findByProductNameContainingIgnoreCase(n).stream()
                    .filter(p -> p.getProductName() != null && p.getProductName().trim().equalsIgnoreCase(n))
                    .toList();
            if (same.size() == 1) return same.get(0);
            Product byKey = matchByName(n, productRepository.findAll());
            if (byKey != null) return byKey;
        }
        return null; // DP bill podumbodhu select pannuvaaru
    }

    /**
     * Portal per ("SALT PISTA(100GM)") DMS per ("Salted Pista(100 grams)-001-MRP:-540")
     * oda spelling/unit vithiyaasam irundhaalum match pannum. Orey oru product match aanaa mattum.
     */
    private static Product matchByName(String name, List<Product> products) {
        String k = com.spartan.dms.util.ProductNameMatcher.key(name);
        if (k == null) return null;
        Product found = null;
        for (Product p : products) {
            if (k.equals(com.spartan.dms.util.ProductNameMatcher.key(p.getProductName()))) {
                if (found != null) return null; // rendu match — DP select pannattum
                found = p;
            }
        }
        return found;
    }

    /**
     * Munnaadi vandha SO order items la product link illaama irundhaa (not linked),
     * per vechu DMS product oda link pannum. App start aagumbodhum, Admin endpoint la irundhum odum.
     */
    @Transactional
    public int relinkUnlinkedItems() {
        List<Product> products = productRepository.findAll();
        int linked = 0;
        for (PortalOrder o : orderRepository.findAll()) {
            for (PortalOrderItem it : o.getItems()) {
                if (it.getProduct() != null) continue;
                Product p = matchByName(it.getProductName(), products);
                if (p != null) {
                    it.setProduct(p);
                    linked++;
                }
            }
        }
        if (linked > 0) {
            auditLogService.log("UPDATE", "PORTAL_ORDER", null,
                    "Linked " + linked + " SO order item(s) to DMS products by name");
        }
        return linked;
    }

    private Shop resolveShop(PortalOrder o, Long requestedShopId) {
        Long dpId = o.getDistributor().getId();
        if (requestedShopId != null) {
            Shop s = shopRepository.findById(requestedShopId)
                    .orElseThrow(() -> new ResourceNotFoundException("Shop not found"));
            if (s.getDistributor() == null || !s.getDistributor().getId().equals(dpId)) {
                throw new BadRequestException("That shop does not belong to this Distributor");
            }
            return s;
        }
        if (o.getShop() != null) return o.getShop();

        String mobile = o.getShopMobile();
        if (mobile != null) {
            Optional<Shop> found = shopRepository.findFirstByMobileNumber(mobile);
            if (found.isPresent()) {
                Shop s = found.get();
                if (s.getDistributor() != null && s.getDistributor().getId().equals(dpId)) return s;
                throw new BadRequestException("Shop mobile " + mobile
                        + " is already used by another Distributor's shop in DMS. Pick the shop manually.");
            }
            if (mobile.matches("^[6-9]\\d{9}$")) {
                Shop s = Shop.builder()
                        .shopName(o.getShopName())
                        .ownerName(nz(o.getShopOwner(), o.getShopName()))
                        .mobileNumber(mobile)
                        .address(o.getShopAddress())
                        .distributor(o.getDistributor())
                        .remarks("Auto-created from staff portal SO order " + o.getPortalOrderId())
                        .active(true)
                        .build();
                s = shopRepository.save(s);
                auditLogService.log("CREATE", "SHOP", s.getId(), "Shop auto-created from SO order " + o.getPortalOrderId());
                return s;
            }
        }
        throw new BadRequestException("This shop has no valid mobile number — select the shop from your DMS shop list");
    }

    private PortalOrder loadForCurrentUser(Long id) {
        PortalOrder o = orderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found"));
        if (securityUtils.isAdmin()) return o;
        if (!securityUtils.isDistributor()) throw new ForbiddenException("Not allowed");
        Long mine = securityUtils.getScopedDistributorId();
        if (!o.getDistributor().getId().equals(mine)) {
            throw new ForbiddenException("This order belongs to another Distributor");
        }
        return o;
    }

    private static void requireStatus(PortalOrder o, PortalOrderStatus st) {
        if (o.getStatus() != st) {
            throw new BadRequestException("Order is " + o.getStatus() + ", expected " + st);
        }
    }

    private static PortalOrderStatus parseStatus(String s) {
        try {
            return PortalOrderStatus.valueOf(s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Unknown status " + s);
        }
    }

    private OrderView toView(PortalOrder o) {
        Invoice inv = o.getInvoice();
        Distributor d = o.getDistributor();
        List<ItemView> items = o.getItems().stream().map(it -> new ItemView(
                it.getId(),
                it.getProduct() != null ? it.getProduct().getId() : null,
                it.getProduct() != null ? it.getProduct().getProductCode() : null,
                it.getProductName(), it.getQuantity(), it.getUnitPrice(), it.getBilledQuantity())).toList();
        List<InvoiceLineView> invLines = inv == null ? List.of()
                : invoiceItemRepository.findByInvoiceIdWithProduct(inv.getId()).stream()
                    .map(li -> new InvoiceLineView(
                            li.getProduct() != null ? li.getProduct().getProductName() : null,
                            li.getQuantity(), li.getUnitPrice(), li.getGstPercentage(), li.getTotalAmount()))
                    .toList();
        LocalDateTime upd = o.getUpdatedAt();
        if (inv != null && inv.getUpdatedAt() != null && (upd == null || inv.getUpdatedAt().isAfter(upd))) {
            upd = inv.getUpdatedAt();
        }
        return new OrderView(
                o.getId(), o.getPortalOrderId(), o.getStatus().name(),
                d.getId(), d.getDistributorName(), d.getMobileNumber(),
                o.getShop() != null ? o.getShop().getId() : null, o.getPortalShopId(),
                o.getShopName(), o.getShopOwner(), o.getShopMobile(), o.getShopAddress(),
                o.getSoCode(), o.getSoName(), o.getSoMobile(),
                o.getOrderDate(), o.getOrderTotal(), o.getRemarks(), o.getDpNote(),
                inv != null ? inv.getId() : null,
                inv != null ? inv.getInvoiceNumber() : null,
                inv != null ? inv.getInvoiceDate() : null,
                // live bill total: admin bill edit pannaalum correct-aa varum
                inv != null ? inv.getTotalAmount() : o.getBilledAmount(),
                inv != null ? inv.getPaidAmount() : null,
                inv != null ? inv.getReturnedAmount() : null,
                inv != null ? inv.getBalanceAmount() : null,
                inv != null ? inv.getPaymentStatus() : null,
                inv != null ? inv.getInvoiceStatus() : null,
                invLines,
                o.getCreatedAt(), o.getAcceptedAt(), o.getBilledAt(), o.getDeliveredAt(), o.getClosedAt(), upd,
                items,
                o.getBillPhotoPath() != null, o.getBillPhotoBy(), o.getBillPhotoAt());
    }

    private static <T> ApiResponse<T> ok(String msg, T data) {
        return ApiResponse.<T>builder().success(true).message(msg).data(data).build();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String nz(String s, String fallback) {
        return isBlank(s) ? fallback : s;
    }

    private static String trimTo(String s, int max) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static String digits10(String phone) {
        if (phone == null) return null;
        String d = phone.replaceAll("\\D", "");
        if (d.length() > 10) d = d.substring(d.length() - 10);
        return d.length() == 10 ? d : null;
    }
}
