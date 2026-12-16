package com.spartan.dms.qa;

import com.spartan.dms.dto.*;
import com.spartan.dms.entity.*;
import com.spartan.dms.repository.*;
import com.spartan.dms.service.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

/**
 * Exploratory run of the Company -> SS -> DP -> Shop billing flow on a throw-away MySQL.
 * It prints what really happens ("QA| ..."); it never talks to the live site.
 */
@SpringBootTest
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.MethodName.class)
class BillingFlowProbeTest {

    @Autowired InvoiceService invoices;
    @Autowired PaymentService payments;
    @Autowired ProductPricingService pricing;
    @Autowired PortalOrderService portalOrders;
    @Autowired ProductRepository products;
    @Autowired CategoryRepository categories;
    @Autowired SuperStockistRepository sss;
    @Autowired DistributorRepository dps;
    @Autowired ShopRepository shops;
    @Autowired UserRepository users;
    @Autowired WarehouseRepository wh;
    @Autowired InvoiceRepository invoiceRepo;

    @Autowired org.springframework.transaction.support.TransactionTemplate tx;

    /** One web request: a session stays open for the whole call, as open-in-view does on the site. */
    <T> T web(Callable<T> c) {
        return tx.execute(x -> { try { return c.call(); } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new RuntimeException(e); } });
    }

    SuperStockist ss;
    Distributor dp;
    static int n = 0;

    static void out(String s) { System.out.println("QA| " + s); }

    void as(String username, String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                org.springframework.security.core.userdetails.User.withUsername(username).password("x").roles(role).build(),
                null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }
    void admin() { as("admin", "ADMIN"); }
    void ss() { as("superstockist", "SUPER_STOCKIST"); }
    void dp() { as("distributor", "DISTRIBUTOR"); }

    @BeforeEach
    void setUp() {
        ss = sss.findBySuperStockistNameContainingIgnoreCase("Sample Super Stockist").get(0);
        dp = dps.findByMobileNumber("9888888888").orElseThrow();
        admin();
    }
    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    Product product(int companyStock) {
        n++;
        Category c = categories.findAll().stream().findFirst().orElseGet(() -> {
            Category x = new Category();
            x.setCategoryName("QA");
            x.setActive(true);
            return categories.save(x);
        });
        return products.save(Product.builder().productName("QA product " + n + "(100 grams)").productCode("QA" + System.nanoTime())
                .category(c).unit("PACK").stockQuantity(companyStock).minimumStock(0)
                .purchasePrice(bd("90")).ssPrice(bd("100")).distributorPrice(bd("105")).sellingPrice(bd("115.50"))
                .mrp(bd("150")).gstPercentage(bd("5")).active(true).build());
    }
    static BigDecimal bd(String s) { return new BigDecimal(s); }

    InvoiceRequest req(String level, Product p, int qty) {
        InvoiceRequest r = new InvoiceRequest();
        r.setInvoiceLevel(level);
        r.setInvoiceDate(LocalDate.now());
        InvoiceRequest.InvoiceItemRequest i = new InvoiceRequest.InvoiceItemRequest();
        i.setProductId(p.getId());
        i.setQuantity(qty);
        i.setGstPercentage(bd("5"));
        r.setItems(new ArrayList<>(List.of(i)));
        if (level.startsWith("COMPANY")) r.setSuperStockistId(ss.getId());
        if (level.startsWith("SUPER")) { r.setSuperStockistId(ss.getId()); r.setDistributorId(dp.getId()); }
        return r;
    }
    int ssQty(Product p) { return wh.findBySuperStockistIdAndProductId(ss.getId(), p.getId()).map(Warehouse::getQuantity).orElse(0); }
    int dpQty(Product p) { return wh.findByDistributorIdAndProductId(dp.getId(), p.getId()).map(Warehouse::getQuantity).orElse(0); }
    int coQty(Product p) { return products.findById(p.getId()).orElseThrow().getStockQuantity(); }
    String st(Product p) { return "company=" + coQty(p) + " ss=" + ssQty(p) + " dp=" + dpQty(p); }
    String attempt(Callable<?> c) {
        try { Object o = c.call(); return "OK " + (o == null ? "" : o); }
        catch (Throwable t) { return "REFUSED " + t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()).split("\n")[0]; }
    }
    static String tot(InvoiceResponse r) {
        return r.getInvoiceNumber() + " sub=" + r.getSubTotal() + " tax=" + r.getTaxAmount() + " total=" + r.getTotalAmount()
                + " paid=" + r.getPaidAmount() + " status=" + r.getPaymentStatus();
    }
    Shop shop() {
        n++;
        return shops.save(Shop.builder().shopName("QA shop " + n).ownerName("QA").mobileNumber(String.valueOf(9000000000L + (System.nanoTime() % 99999999L)))
                .distributor(dp).active(true).build());
    }

    @Test
    void t01_happyPath() {
        Product p = product(100);
        out("01 company->SS 50: " + tot(invoices.createInvoice(req("COMPANY_TO_SUPER_STOCKIST", p, 50)).getData()) + " | " + st(p));
        ss();
        out("01 SS->DP 20 by SS login: " + tot(invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 20)).getData()) + " | " + st(p));
        dp();
        out("01 DP sees bill in Bills To Me: " + web(() -> invoices.getInvoicesBilledToMe().getData().size()));
    }

    @Test
    void t02_ssWithoutStock() {
        Product p = product(100);
        ss();
        out("02 SS bills with no stock: " + attempt(() -> tot(invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 5)).getData())));
    }

    @Test
    void t03_typedRateAndPaidFlag() {
        Product p = product(100);
        InvoiceRequest r = req("COMPANY_TO_SUPER_STOCKIST", p, 10);
        r.getItems().get(0).setUnitPrice(bd("80"));
        r.setPaymentStatus("PAID");
        r.setPaidAmount(bd("840"));
        InvoiceResponse x = invoices.createInvoice(r).getData();
        out("03 typed rate 80 (master 100), marked PAID -> saved rate " + x.getItems().get(0).getUnitPrice() + ", " + tot(x));
    }

    @Test
    void t04_gstFromClient() {
        Product p = product(100);
        InvoiceRequest r = req("COMPANY_TO_SUPER_STOCKIST", p, 10);
        r.getItems().get(0).setGstPercentage(null);
        out("04 GST left blank on a 5% product: " + tot(invoices.createInvoice(r).getData()));
        InvoiceRequest r2 = req("COMPANY_TO_SUPER_STOCKIST", p, 10);
        r2.getItems().get(0).setGstPercentage(bd("500"));
        out("04 GST 500%: " + attempt(() -> tot(invoices.createInvoice(r2).getData())));
    }

    @Test
    void t05_freeQuantity() {
        Product p = product(100);
        InvoiceRequest r = req("COMPANY_TO_SUPER_STOCKIST", p, 12);
        r.getItems().get(0).setShippedQuantity(13);
        invoices.createInvoice(r);
        out("05 billed 12, shipped 13 (1 free): " + st(p));
    }

    @Test
    void t06_cancelBill() {
        Product p = product(100);
        invoices.createInvoice(req("COMPANY_TO_SUPER_STOCKIST", p, 50));
        InvoiceResponse x = invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 20)).getData();
        out("06 before cancel: " + st(p));
        out("06 cancel: " + attempt(() -> invoices.updateInvoiceStatus(x.getId(), "CANCELLED").getMessage()) + " | " + st(p));
        PaymentRequest pr = new PaymentRequest();
        pr.setInvoiceId(x.getId()); pr.setDistributorId(dp.getId()); pr.setSuperStockistId(ss.getId());
        pr.setAmount(bd("10")); pr.setPaymentMethod("CASH"); pr.setPaymentDate(LocalDate.now());
        out("06 payment on a cancelled bill: " + attempt(() -> payments.createPayment(pr).getMessage()));
        dp();
        out("06 cancelled bill still in DP Bills To Me: "
                + web(() -> invoices.getInvoicesBilledToMe().getData().stream().anyMatch(i -> i.getId().equals(x.getId()))));
    }

    @Test
    void t07_deleteBill() {
        Product p = product(100);
        invoices.createInvoice(req("COMPANY_TO_SUPER_STOCKIST", p, 50));
        InvoiceResponse x = invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 20)).getData();
        out("07 delete: " + attempt(() -> invoices.deleteInvoice(x.getId()).getMessage()) + " | " + st(p));
        InvoiceResponse y = invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 5)).getData();
        out("07 deleted number " + x.getInvoiceNumber() + ", next number given " + y.getInvoiceNumber());
    }

    @Test
    void t08_changeDpOnSavedBill() {
        Product p = product(100);
        invoices.createInvoice(req("COMPANY_TO_SUPER_STOCKIST", p, 50));
        InvoiceResponse x = invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 20)).getData();
        Distributor other = new Distributor();
        other.setDistributorName("QA other DP"); other.setContactPerson("QA"); other.setMobileNumber("9111111111");
        other.setState("Tamil Nadu"); other.setDistrict("Madurai"); other.setSuperStockist(ss); other.setActive(true);
        Distributor o = dps.save(other);
        InvoiceRequest r = req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 20);
        r.setDistributorId(o.getId());
        out("08 edit bill to another DP: " + attempt(() -> web(() -> invoices.updateInvoice(x.getId(), r).getData().getDistributorName()))
                + " | old DP stock=" + dpQty(p) + " new DP stock="
                + wh.findByDistributorIdAndProductId(o.getId(), p.getId()).map(Warehouse::getQuantity).orElse(0));
    }

    @Test
    void t09_billWithNoItems() {
        ss();
        InvoiceRequest r = new InvoiceRequest();
        r.setInvoiceLevel("SUPER_STOCKIST_TO_DISTRIBUTOR"); r.setInvoiceDate(LocalDate.now());
        r.setSuperStockistId(ss.getId()); r.setDistributorId(dp.getId()); r.setTotalAmount(bd("99999"));
        out("09 SS saves a bill with no products, total 99999: " + attempt(() -> tot(invoices.createInvoice(r).getData())));
    }

    @Test
    void t10_futureAndOldDate() {
        Product p = product(100);
        InvoiceRequest r = req("COMPANY_TO_SUPER_STOCKIST", p, 1);
        r.setInvoiceDate(LocalDate.now().plusYears(1));
        out("10 bill dated next year: " + attempt(() -> tot(invoices.createInvoice(r).getData())));
    }

    @Test
    void t11_soOrderBill() {
        Product p = product(100);
        invoices.createInvoice(req("COMPANY_TO_SUPER_STOCKIST", p, 50));
        invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 30));
        Shop s = shop();
        InvoiceRequest direct = req("DISTRIBUTOR_TO_SHOP", p, 10);
        direct.setDistributorId(dp.getId()); direct.setShopId(s.getId());
        out("11 DP normal bill 10 pcs: " + tot(invoices.createInvoice(direct).getData()));
        var v = web(() -> portalOrders.receiveFromPortal(new PortalOrderService.PortalOrderPush("qa" + System.nanoTime(), dp.getId(), null, "qs", s.getShopName(), null,
                s.getMobileNumber(), null, "SO1", "QA SO", null, LocalDate.now(), null, null,
                List.of(new PortalOrderService.PushItem(p.getId(), null, p.getProductName(), 10, bd("115.50"))))).getData());
        Long inv = web(() -> portalOrders.bill(v.id(), new PortalOrderService.BillRequest(s.getId(), null,
                List.of(new PortalOrderService.BillLine(v.items().get(0).id(), p.getId(), 10)))).getData().invoiceId());
        out("11 same 10 pcs billed from SO Orders: " + tot(web(() -> invoices.getInvoiceById(inv).getData())));
        out("11 admin cancels that bill: " + attempt(() -> web(() -> invoices.updateInvoiceStatus(inv, "CANCELLED").getMessage()))
                + " | SO order is now " + web(() -> portalOrders.get(v.id()).getData().status()) + " | dp stock " + dpQty(p));
        out("11 admin deletes that bill: " + attempt(() -> web(() -> invoices.deleteInvoice(inv).getMessage()))
                + " | dp stock " + dpQty(p));
    }

    @Test
    void t12_otherSsDp() {
        Product p = product(100);
        SuperStockist o = new SuperStockist();
        o.setSuperStockistName("QA other SS"); o.setContactPerson("QA"); o.setMobileNumber("9222222222");
        o.setState("Tamil Nadu"); o.setDistrict("Madurai"); o.setActive(true);
        SuperStockist os = sss.save(o);
        Distributor d = new Distributor();
        d.setDistributorName("QA DP of other SS"); d.setContactPerson("QA"); d.setMobileNumber("9333333333");
        d.setState("Tamil Nadu"); d.setDistrict("Madurai"); d.setSuperStockist(os); d.setActive(true);
        Distributor od = dps.save(d);
        ss();
        InvoiceRequest r = req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 1);
        r.setDistributorId(od.getId());
        out("12 SS bills another SS's DP: " + attempt(() -> tot(invoices.createInvoice(r).getData())));
        out("12 SS raises Company bill for himself: " + attempt(() -> tot(invoices.createInvoice(req("COMPANY_TO_SUPER_STOCKIST", p, 1)).getData())));
    }

    @Test
    void t13_twoBillsSameMoment() throws Exception {
        Product p = product(100);
        invoices.createInvoice(req("COMPANY_TO_SUPER_STOCKIST", p, 50));
        int threads = 8;
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> f = new ArrayList<>();
        for (int i = 0; i < threads; i++) f.add(ex.submit(() -> {
            admin();
            go.await();
            return attempt(() -> tot(invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 10)).getData()));
        }));
        go.countDown();
        int ok = 0;
        Map<String, Integer> why = new TreeMap<>();
        for (Future<String> x : f) { String s = x.get(60, TimeUnit.SECONDS); if (s.startsWith("OK")) ok++; else why.merge(s.substring(0, Math.min(150, s.length())), 1, Integer::sum); }
        ex.shutdown();
        out("13 SS has 50; 8 bills of 10 at the same moment: saved=" + ok + " (" + ok * 10 + " pcs) | " + st(p) + " | refused " + why);
    }

    @Test
    void t14_specialPrice() {
        Product p = product(100);
        PartnerPriceRequest pr = new PartnerPriceRequest();
        pr.setPrice(bd("90"));
        pricing.setDistributorPrice(p.getId(), dp.getId(), pr);
        invoices.createInvoice(req("COMPANY_TO_SUPER_STOCKIST", p, 50));
        InvoiceResponse x = invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 10)).getData();
        out("14 DP special price 90 (master 105): saved rate " + x.getItems().get(0).getUnitPrice() + " " + tot(x));
    }

    @Test
    void t15_pdfAndPayment() {
        Product p = product(100);
        invoices.createInvoice(req("COMPANY_TO_SUPER_STOCKIST", p, 50));
        InvoiceResponse x = invoices.createInvoice(req("SUPER_STOCKIST_TO_DISTRIBUTOR", p, 10)).getData();
        out("15 server PDF: " + attempt(() -> web(() -> invoices.generateInvoicePdfBytes(x.getId()).length + " bytes")));
        ss();
        PaymentRequest pr = new PaymentRequest();
        pr.setInvoiceId(x.getId()); pr.setDistributorId(dp.getId()); pr.setSuperStockistId(ss.getId());
        pr.setAmount(x.getTotalAmount()); pr.setPaymentMethod("CASH"); pr.setPaymentDate(LocalDate.now());
        out("15 SS records full payment: " + attempt(() -> payments.createPayment(pr).getMessage()) + " -> "
                + attempt(() -> web(() -> tot(invoices.getInvoiceById(x.getId()).getData()))));
        out("15 pay again: " + attempt(() -> payments.createPayment(pr).getMessage()));
    }
}
