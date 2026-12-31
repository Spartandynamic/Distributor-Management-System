package com.spartan.dms.billing;

import com.spartan.dms.dto.*;
import com.spartan.dms.entity.*;
import com.spartan.dms.exception.BadRequestException;
import com.spartan.dms.repository.*;
import com.spartan.dms.service.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** Billing rules, end to end on a real (throw-away) MySQL. Needs DB_URL etc.; CI provides it. */
@SpringBootTest
@ActiveProfiles("test")
class BillingRulesIT {

    static final String CO = "COMPANY_TO_SUPER_STOCKIST", SSDP = "SUPER_STOCKIST_TO_DISTRIBUTOR", SHOP = "DISTRIBUTOR_TO_SHOP";

    @Autowired InvoiceService invoices;
    @Autowired PortalOrderService portalOrders;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired SuperStockistRepository sss;
    @Autowired DistributorRepository dps;
    @Autowired ShopRepository shops;
    @Autowired WarehouseRepository wh;
    @Autowired TransactionTemplate tx;
    @Autowired WarehouseService warehouse;
    @Autowired InvoiceRepository invoiceRows;
    @Autowired UserRepository users;
    @Autowired StockMovementRepository movements;
    @Autowired com.spartan.dms.config.InvoiceCounterInitializer numbering;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    SuperStockist ss;
    Distributor dp;
    Product p;

    <T> T web(Callable<T> c) {
        return tx.execute(x -> { try { return c.call(); } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new RuntimeException(e); } });
    }
    void as(String user, String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                org.springframework.security.core.userdetails.User.withUsername(user).password("x").roles(role).build(),
                null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }
    static BigDecimal bd(String s) { return new BigDecimal(s); }
    static void eq(String expected, BigDecimal actual) { assertEquals(0, bd(expected).compareTo(actual), "expected " + expected + " but was " + actual); }
    static String mobile() { return String.valueOf(9000000000L + ThreadLocalRandom.current().nextLong(999999999L)); }
    static LocalDate today() { return LocalDate.now(ZoneId.of("Asia/Kolkata")); }

    @BeforeEach
    void setUp() {
        as("admin", "ADMIN");
        ss = sss.findBySuperStockistNameContainingIgnoreCase("Sample Super Stockist").get(0);
        ss.setGstNumber("33ABCDE1234F1Z6"); ss = sss.save(ss);
        dp = newDp(null);
        p = newProduct();
    }
    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    Distributor newDp(String gst) {
        Distributor d = new Distributor();
        d.setDistributorName("DP " + System.nanoTime()); d.setContactPerson("Person"); d.setMobileNumber(mobile());
        d.setAddress("12 Test Street"); d.setState("Tamil Nadu"); d.setDistrict("Madurai"); d.setGstNumber(gst);
        d.setSuperStockist(ss); d.setActive(true);
        return dps.save(d);
    }
    Product newProduct() {
        Category c = categories.findAll().stream().findFirst().orElseGet(() -> {
            Category x = new Category(); x.setCategoryName("Test"); x.setActive(true); return categories.save(x);
        });
        return products.save(Product.builder().productName("Test pack " + System.nanoTime()).productCode("T" + System.nanoTime())
                .category(c).unit("PACK").stockQuantity(100).minimumStock(0).purchasePrice(bd("90")).ssPrice(bd("100"))
                .distributorPrice(bd("105")).sellingPrice(bd("115.50")).mrp(bd("150")).gstPercentage(bd("5")).active(true).build());
    }
    Shop newShop() {
        return shops.save(Shop.builder().shopName("Shop " + System.nanoTime()).ownerName("Owner").mobileNumber(mobile()).distributor(dp).active(true).build());
    }
    InvoiceRequest req(String level, int billed, Integer shipped) {
        InvoiceRequest r = new InvoiceRequest();
        r.setInvoiceLevel(level); r.setInvoiceDate(today());
        InvoiceRequest.InvoiceItemRequest i = new InvoiceRequest.InvoiceItemRequest();
        i.setProductId(p.getId()); i.setQuantity(billed); i.setShippedQuantity(shipped);
        r.setItems(new ArrayList<>(List.of(i)));
        if (!level.equals(SHOP)) r.setSuperStockistId(ss.getId());
        if (!level.equals(CO)) r.setDistributorId(dp.getId());
        return r;
    }
    InvoiceResponse bill(InvoiceRequest r) { return web(() -> invoices.createInvoice(r).getData()); }
    void stock(int company, int ssQty, int dpQty) {
        assertEquals(List.of(company, ssQty, dpQty), List.of(
                products.findById(p.getId()).orElseThrow().getStockQuantity(),
                wh.findBySuperStockistIdAndProductId(ss.getId(), p.getId()).map(Warehouse::getQuantity).orElse(0),
                wh.findByDistributorIdAndProductId(dp.getId(), p.getId()).map(Warehouse::getQuantity).orElse(0)), "company / SS / DP stock");
    }

    @Test
    void ssToDpPriceAlreadyHasGstAndMovesShippedQuantity() {
        bill(req(CO, 50, null));
        as("superstockist", "SUPER_STOCKIST");
        InvoiceResponse b = bill(req(SSDP, 12, 13));                 // 12 billed + 1 free
        eq("1200", b.getSubTotal()); eq("60", b.getTaxAmount()); eq("1260", b.getTotalAmount());
        stock(50, 37, 13);
        assertEquals(ss.getSuperStockistName(), b.getSeller().getName());
        assertEquals(dp.getDistributorName(), b.getBuyer().getName());
        assertTrue(b.getBuyer().getAddress().contains("12 Test Street"));
        assertTrue(web(() -> invoices.generateInvoicePdfBytes(b.getId())).length > 500);
        as("admin", "ADMIN");
        web(() -> invoices.deleteInvoice(b.getId()));
        stock(50, 50, 0);
    }

    /** Admin typed Lalitha's bills for her: they are her sales, not bills she has to pay. */
    @Test
    void billsAdminEntersForASuperStockistAreTheSuperStockistsOwn() {
        Long fromCompany = bill(req(CO, 50, null)).getId();
        Long toDp = bill(req(SSDP, 10, null)).getId();               // both typed by admin
        as("superstockist", "SUPER_STOCKIST");
        Long typedBySs = bill(req(SSDP, 5, null)).getId();
        List<Long> sales = web(() -> invoices.getAllInvoices().getData()).stream().map(InvoiceResponse::getId).toList();
        List<Long> owed = web(() -> invoices.getInvoicesBilledToMe().getData()).stream().map(InvoiceResponse::getId).toList();
        assertTrue(sales.containsAll(List.of(toDp, typedBySs))); assertFalse(sales.contains(fromCompany));
        assertTrue(owed.contains(fromCompany)); assertFalse(owed.contains(toDp)); assertFalse(owed.contains(typedBySs));
    }

    List<PortalOrderService.DpStockRow> received() {
        return web(() -> portalOrders.dpStockSince(today()).getData()).stream().filter(r -> r.distributorId().equals(dp.getId())).toList();
    }

    /** Staff portal DP stock: shipped pieces of SS bills; deleted bills and shop bills never count. */
    @Test
    void portalGetsThePiecesADpReceived() {
        bill(req(CO, 50, null));
        assertTrue(received().isEmpty());
        InvoiceRequest back = req(SSDP, 12, 13); back.setInvoiceDate(today().minusDays(3));
        InvoiceResponse b = bill(back);
        assertEquals(1, received().size());
        PortalOrderService.DpStockRow r = received().get(0);
        eq("13", r.quantity()); assertEquals(p.getId(), r.productId()); assertEquals(b.getInvoiceNumber(), r.voucherNo());
        assertEquals(today(), r.date());                              // back-dated bill never changes older days
        InvoiceRequest shop = req(SHOP, 4, null); shop.setShopId(newShop().getId());
        bill(shop);
        eq("13", received().get(0).quantity());
        web(() -> invoices.deleteInvoice(b.getId()));
        assertTrue(received().isEmpty());
        assertTrue(web(() -> portalOrders.dpStockSince(today().plusDays(1)).getData()).isEmpty());
    }

    @Test
    void clientCannotChangePriceOrGst() {
        InvoiceRequest r = req(CO, 10, null);
        r.getItems().get(0).setUnitPrice(bd("1")); r.getItems().get(0).setGstPercentage(bd("500"));
        eq("1000", bill(r).getTotalAmount());
        InvoiceRequest blank = req(CO, 10, null);
        eq("47.62", bill(blank).getTaxAmount());
    }

    /** 15 Dec 2026 paper bill: Walnut 100g, 600 pcs at 142.90 + 5% GST, 1% discount. DMS price 150 has the GST in it. */
    @Test
    void matchesThePaperBill() {
        p.setSsPrice(bd("150")); p.setStockQuantity(1000); p = products.save(p);
        InvoiceRequest r = req(CO, 600, null);
        r.getItems().get(0).setDiscountAmount(bd("900"));
        InvoiceResponse b = bill(r);
        eq("89100", b.getTotalAmount()); eq("84857.14", b.getSubTotal()); eq("4242.86", b.getTaxAmount());
    }

    @Test
    void sellerWithoutGstNumberShowsNoGstButSameTotal() {
        bill(req(CO, 20, null));
        ss.setGstNumber(null); ss = sss.save(ss);
        InvoiceResponse b = bill(req(SSDP, 12, null));
        eq("1260", b.getTotalAmount()); eq("0", b.getTaxAmount());
    }

    @Test
    void shopPriceIsFinalOnBothBillingScreens() {
        bill(req(CO, 60, null)); bill(req(SSDP, 50, null));
        Shop s = newShop();
        InvoiceRequest r = req(SHOP, 10, null); r.setShopId(s.getId());
        InvoiceResponse direct = bill(r);
        eq("1155", direct.getTotalAmount()); eq("0", direct.getTaxAmount());

        InvoiceResponse fromOrder = web(() -> invoices.getInvoiceById(billSoOrder(s)).getData());
        eq("1155", fromOrder.getTotalAmount()); eq("0", fromOrder.getTaxAmount());

        dp.setGstNumber("33ABCDE1234F1Z5"); dp = dps.save(dp);       // registered DP: same total, GST shown from inside it
        InvoiceResponse gst = bill(r);
        eq("1155", gst.getTotalAmount()); eq("55", gst.getTaxAmount()); eq("1100", gst.getSubTotal());
    }

    Long billSoOrder(Shop s) {
        var v = portalOrders.receiveFromPortal(new PortalOrderService.PortalOrderPush("o" + System.nanoTime(), dp.getId(), null, "s", s.getShopName(),
                null, s.getMobileNumber(), null, "SO1", "SO", null, today(), null, null,
                List.of(new PortalOrderService.PushItem(p.getId(), null, p.getProductName(), 10, bd("115.50"))))).getData();
        return portalOrders.bill(v.id(), new PortalOrderService.BillRequest(s.getId(), null,
                List.of(new PortalOrderService.BillLine(portalOrders.get(v.id()).getData().items().get(0).id(), p.getId(), 10)))).getData().invoiceId();
    }

    @Test
    void deletingAnSoOrderBillReopensTheOrder() {
        bill(req(CO, 60, null)); bill(req(SSDP, 50, null));
        Shop s = newShop();
        Long inv = web(() -> billSoOrder(s));
        stock(40, 10, 40);
        web(() -> invoices.deleteInvoice(inv));
        stock(40, 10, 50);
        var o = web(() -> portalOrders.listForCurrentUser("ACCEPTED").getData().stream()
                .filter(x -> s.getShopName().equals(x.shopName())).findFirst().orElseThrow());
        assertNull(o.invoiceId());
        assertNotNull(web(() -> portalOrders.bill(o.id(), new PortalOrderService.BillRequest(s.getId(), null,
                List.of(new PortalOrderService.BillLine(o.items().get(0).id(), p.getId(), 10)))).getData().invoiceId()));
    }

    /** Kai bill photo: upload mattum pannaa stock maaraadhu; photo la irukkura qty ku bill podanum. */
    @Test
    void billPhotoIsProofAndTheBillFollowsTheCheckedQuantity() {
        bill(req(CO, 60, null)); bill(req(SSDP, 50, null));
        Shop s = newShop();
        var o = web(() -> portalOrders.receiveFromPortal(new PortalOrderService.PortalOrderPush("ph" + System.nanoTime(), dp.getId(), null, "s",
                s.getShopName(), null, s.getMobileNumber(), null, "SO1", "SO", null, today(), null, null,
                List.of(new PortalOrderService.PushItem(p.getId(), null, p.getProductName(), 10, bd("115.50"))))).getData());
        assertFalse(o.hasBillPhoto());
        byte[] jpg = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3};
        var photo = new org.springframework.mock.web.MockMultipartFile("file", "bill \"1\".jpg", "image/jpeg", jpg);
        var fake = new org.springframework.mock.web.MockMultipartFile("file", "x.jpg", "image/jpeg", "<html>".getBytes());
        assertThrows(com.spartan.dms.exception.FileStorageException.class, () -> web(() -> portalOrders.uploadBillPhoto(o.id(), fake)));

        var up = web(() -> portalOrders.uploadBillPhoto(o.id(), photo).getData());
        assertTrue(up.hasBillPhoto()); assertEquals("PENDING", up.status()); assertNotNull(up.billPhotoBy());
        stock(40, 10, 50);

        var billed = web(() -> portalOrders.bill(o.id(), new PortalOrderService.BillRequest(s.getId(), null,
                List.of(new PortalOrderService.BillLine(o.items().get(0).id(), p.getId(), 6)))).getData());
        assertEquals("BILLED", billed.status()); assertTrue(billed.hasBillPhoto());
        stock(40, 10, 44);
        assertArrayEquals(jpg, web(() -> portalOrders.billPhoto(o.id())).bytes());

        as("distributor", "DISTRIBUTOR");                             // another DP
        assertThrows(com.spartan.dms.exception.ForbiddenException.class, () -> web(() -> portalOrders.billPhoto(o.id())));
        assertThrows(com.spartan.dms.exception.ForbiddenException.class, () -> web(() -> portalOrders.uploadBillPhoto(o.id(), photo)));
    }

    @Test
    void wrongBillsAreRefused() {
        InvoiceRequest none = req(CO, 1, null); none.setItems(null); none.setTotalAmount(bd("99999"));
        assertThrows(BadRequestException.class, () -> bill(none));
        InvoiceRequest future = req(CO, 1, null); future.setInvoiceDate(today().plusDays(1));
        assertThrows(BadRequestException.class, () -> bill(future));
        InvoiceRequest noProduct = req(CO, 1, null); noProduct.getItems().get(0).setProductId(null);
        assertThrows(BadRequestException.class, () -> bill(noProduct));
        assertThrows(BadRequestException.class, () -> bill(req(SSDP, 1, null)));   // SS has no stock
        bill(req(CO, 10, null));
        assertThrows(BadRequestException.class, () -> bill(req(SSDP, 10, 11)));    // free piece needs stock too
        InvoiceResponse b = bill(req(SSDP, 5, null));
        assertThrows(BadRequestException.class, () -> web(() -> invoices.updateInvoiceStatus(b.getId(), "CANCELLED")));
        InvoiceRequest other = req(SSDP, 5, null); other.setDistributorId(newDp(null).getId());
        assertThrows(BadRequestException.class, () -> web(() -> invoices.updateInvoice(b.getId(), other)));
        stock(90, 5, 5);
    }

    /** Stock a Super Stockist already has: entered without a bill, Company stock untouched, then billable. */
    @Test
    void existingSuperStockistStockIsEnteredWithoutABill() {
        long bills = web(() -> (long) invoices.getAllInvoices().getData().size());
        count(40, 0); stock(100, 40, 0);
        count(25, 40); stock(100, 25, 0);
        assertThrows(BadRequestException.class, () -> count(99, 40));    // stock moved since the form was opened
        assertThrows(BadRequestException.class, () -> count(-1, 25));
        as("superstockist", "SUPER_STOCKIST");
        assertThrows(RuntimeException.class, () -> count(500, 25));
        stock(100, 25, 0);
        assertEquals(bills, web(() -> { as("admin", "ADMIN"); return (long) invoices.getAllInvoices().getData().size(); }));
        bill(req(SSDP, 10, null));
        stock(100, 15, 10);
    }
    void count(int qty, int before) {
        web(() -> warehouse.saveSuperStockistStockCount(ss.getId(), new StockCountRequest(
                List.of(new StockCountRequest.Line(p.getId(), qty, before)))));
    }

    /** While ordering, a DP sees what their own Super Stockist has: quantity only, never the SS rate. */
    @Test
    void dpSeesOwnSuperStockistsStock() {
        bill(req(CO, 50, null)); bill(req(SSDP, 12, 13));
        Product none = newProduct();
        Long login = web(() -> users.findByUsername("distributor").orElseThrow().getDistributor().getId());
        Distributor me = dps.findById(login).orElseThrow();
        me.setSuperStockist(ss); dps.save(me);
        as("distributor", "DISTRIBUTOR");
        Map<Long, WarehouseResponse> seen = new HashMap<>();
        web(() -> warehouse.getMySuperStockistStock().getData()).forEach(r -> seen.put(r.getProductId(), r));
        assertEquals(37, seen.get(p.getId()).getQuantity());
        assertEquals(0, seen.get(none.getId()).getQuantity());
        assertNull(seen.get(p.getId()).getUnitPrice());
        as("superstockist", "SUPER_STOCKIST");
        assertThrows(com.spartan.dms.exception.ForbiddenException.class, () -> web(() -> warehouse.getMySuperStockistStock()));
    }

    @Test
    void eachLevelHasItsOwnNumberSeries() {
        assertEquals("INVS-01", InvoiceService.formatInvoiceNumber(com.spartan.dms.enums.InvoiceLevel.COMPANY_TO_SUPER_STOCKIST, 1));
        String s1 = bill(req(CO, 20, null)).getInvoiceNumber();
        String d1 = bill(req(SSDP, 10, null)).getInvoiceNumber();
        String s2 = bill(req(CO, 5, null)).getInvoiceNumber();
        InvoiceRequest r = req(SHOP, 2, null); r.setShopId(newShop().getId());
        String h1 = bill(r).getInvoiceNumber();
        assertTrue(s1.matches("INVS-\\d{2,}"), s1); assertTrue(d1.matches("INVD-\\d{2,}"), d1); assertTrue(h1.matches("INVSH-\\d{2,}"), h1);
        assertEquals(Integer.parseInt(s1.substring(5)) + 1, Integer.parseInt(s2.substring(5)));   // the DP bill in between used no SS number
    }

    /** Old INV-1001 style bills move to the new series once, and can still be deleted cleanly. */
    @Test
    void oldNumbersMoveToTheNewSeriesOnce() {
        InvoiceResponse co = bill(req(CO, 20, null)), dpBill = bill(req(SSDP, 5, null));
        String oldCo = "INV-" + System.nanoTime(), oldDp = "INV-" + System.nanoTime();
        for (String[] x : new String[][]{{co.getInvoiceNumber(), oldCo}, {dpBill.getInvoiceNumber(), oldDp}}) {
            jdbc.update("UPDATE invoices SET invoice_number = ? WHERE invoice_number = ?", x[1], x[0]);
            jdbc.update("UPDATE stock_movements SET reference_id = ? WHERE reference_id = ?", x[1], x[0]);
            jdbc.update("UPDATE product_ledger SET voucher_no = ? WHERE voucher_no = ?", x[1], x[0]);
        }
        numbering.run();
        String newCo = invoiceRows.findById(co.getId()).orElseThrow().getInvoiceNumber();
        String newDp = invoiceRows.findById(dpBill.getId()).orElseThrow().getInvoiceNumber();
        assertTrue(newCo.startsWith("INVS-"), newCo); assertTrue(newDp.startsWith("INVD-"), newDp);
        assertEquals(1, movements.findByReferenceTypeAndReferenceId("INVOICE", newCo).size());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM product_ledger WHERE voucher_no IN (?, ?)", Integer.class, oldCo, oldDp));
        numbering.run();                                              // a restart changes nothing
        assertEquals(newCo, invoiceRows.findById(co.getId()).orElseThrow().getInvoiceNumber());
        web(() -> invoices.deleteInvoice(co.getId()));
        assertEquals(0, movements.findByReferenceTypeAndReferenceId("INVOICE", newCo).size());
    }

    @Test
    void deletedNumberIsNotGivenAgain() {
        InvoiceResponse a = bill(req(CO, 1, null));
        web(() -> invoices.deleteInvoice(a.getId()));
        assertNotEquals(a.getInvoiceNumber(), bill(req(CO, 1, null)).getInvoiceNumber());
    }

    @Test
    void billsAtTheSameMomentAllGetTheirOwnNumberAndNeverOversell() throws Exception {
        bill(req(CO, 50, null));
        int n = 8;
        ExecutorService ex = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> f = new ArrayList<>();
        for (int i = 0; i < n; i++) f.add(ex.submit(() -> {
            as("admin", "ADMIN"); go.await();
            try { return bill(req(SSDP, 10, null)).getInvoiceNumber(); } catch (BadRequestException e) { return null; }
        }));
        go.countDown();
        List<String> numbers = new ArrayList<>();
        for (Future<String> x : f) { String s = x.get(60, TimeUnit.SECONDS); if (s != null) numbers.add(s); }
        ex.shutdown();
        assertEquals(5, numbers.size());
        assertEquals(5, new HashSet<>(numbers).size());
        stock(50, 0, 50);
    }
}
