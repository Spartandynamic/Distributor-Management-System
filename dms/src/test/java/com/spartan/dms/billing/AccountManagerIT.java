package com.spartan.dms.billing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.spartan.dms.entity.*;
import com.spartan.dms.repository.*;
import com.spartan.dms.security.JwtUtil;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.*;
import java.time.LocalDate;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;

/** Account Manager over real HTTP + MySQL: own page works, every other DMS API stays closed. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AccountManagerIT {

    @Value("${local.server.port}") int port;
    @Autowired UserRepository users;
    @Autowired RoleRepository roles;
    @Autowired DistributorRepository dps;
    @Autowired PortalOrderRepository orders;
    @Autowired JwtUtil jwt;
    final ObjectMapper om = new ObjectMapper();
    String am;
    Distributor dp;

    static String mobile() { return String.valueOf(9000000000L + ThreadLocalRandom.current().nextLong(999999999L)); }

    @BeforeEach
    void setUp() {
        String un = "am" + System.nanoTime();
        users.save(User.builder().fullName("Kavitha").username(un).mobileNumber(mobile()).password("x")
                .role(roles.findByRoleName("ACCOUNT_MANAGER").orElseThrow()).active(true).build());
        am = jwt.generateToken(un);
        dp = dps.save(Distributor.builder().distributorName("DP " + un).contactPerson("P").mobileNumber(mobile()).active(true).build());
        orders.save(PortalOrder.builder().portalOrderId("o" + un).distributor(dp).shopName("Shop").orderDate(LocalDate.now())
                .orderTotal(new BigDecimal("1036.20")).build());
    }

    HttpResponse<String> call(String token, String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
    JsonNode ok(String method, String path, String body) throws Exception {
        HttpResponse<String> r = call(am, method, path, body);
        assertEquals(200, r.statusCode(), path + " " + r.body());
        return om.readTree(r.body()).get("data");
    }

    /** URL-level block: Spring's /error page turns the 403 into 401. Both mean closed; no data may come back. */
    static void blocked(HttpResponse<String> r, String what) {
        assertTrue(r.statusCode() == 401 || r.statusCode() == 403, what + " -> " + r.statusCode());
        assertFalse(r.body().contains("\"success\":true"), what);
    }

    @Test
    void callsAndIssuesWork() throws Exception {
        JsonNode row = null;
        for (JsonNode x : ok("GET", "/api/v1/dp-care/distributors", null)) if (x.get("id").asLong() == dp.getId()) row = x;
        assertNotNull(row);
        assertEquals(1, row.get("pending").asInt());
        assertEquals(LocalDate.now().toString(), row.get("oldestPending").asText());
        long id = ok("POST", "/api/v1/dp-care/calls", "{\"distributorId\":" + dp.getId()
                + ",\"callStatus\":\"REACHED\",\"issueType\":\"Billing problem\",\"remarks\":\"பில் வரவில்லை\"}").get("id").asLong();
        JsonNode d = ok("GET", "/api/v1/dp-care/distributors/" + dp.getId(), null);
        assertEquals(1, d.get("orders").size());
        assertEquals("பில் வரவில்லை", d.get("log").get(0).get("remarks").asText());
        assertEquals("RESOLVED", ok("POST", "/api/v1/dp-care/issues/" + id + "/resolve", "{\"note\":\"done\"}").get("issueStatus").asText());
        assertTrue(ok("GET", "/api/v1/dp-care/report?from=" + LocalDate.now() + "&to=" + LocalDate.now(), null).size() >= 1);
    }

    @Test
    void everythingElseIsClosed() throws Exception {
        for (String p : new String[]{"users", "distributors", "shops", "products", "invoices", "payments", "portal-orders",
                "product-requests", "stock-transfers", "warehouse/me", "dashboard", "notifications", "categories"})
            blocked(call(am, "GET", "/api/v1/" + p, null), p);
        blocked(call(am, "POST", "/api/v1/invoices", "{}"), "create invoice");
        assertEquals(401, call(null, "GET", "/api/v1/dp-care/distributors", null).statusCode());
        assertEquals(200, call(null, "GET", "/account-manager.html", null).statusCode());
        assertEquals(200, call(null, "GET", "/js/call-pdf.js", null).statusCode());
    }

    @Test
    void otherLoginsAreAsBefore() throws Exception {
        String admin = jwt.generateToken("admin"), ss = jwt.generateToken("superstockist"), d = jwt.generateToken("distributor");
        for (String p : new String[]{"users", "distributors", "invoices", "portal-orders", "dp-care/distributors"})
            assertEquals(200, call(admin, "GET", "/api/v1/" + p, null).statusCode(), p);
        assertEquals(200, call(ss, "GET", "/api/v1/invoices", null).statusCode());
        assertEquals(200, call(d, "GET", "/api/v1/portal-orders", null).statusCode());
        blocked(call(ss, "GET", "/api/v1/dp-care/distributors", null), "dp-care");
        blocked(call(d, "GET", "/api/v1/dp-care/distributors", null), "dp-care");
        assertEquals(401, call(null, "GET", "/api/v1/invoices", null).statusCode());
    }
}
