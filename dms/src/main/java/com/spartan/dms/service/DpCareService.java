package com.spartan.dms.service;

import com.spartan.dms.entity.*;
import com.spartan.dms.enums.InvoiceLevel;
import com.spartan.dms.enums.PortalOrderStatus;
import com.spartan.dms.exception.BadRequestException;
import com.spartan.dms.exception.ResourceNotFoundException;
import com.spartan.dms.repository.DistributorRepository;
import com.spartan.dms.repository.DpCareLogRepository;
import com.spartan.dms.repository.WarehouseRepository;
import com.spartan.dms.security.SecurityUtils;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/*
 * Account Manager: DP ku call panni, avanga problem ah note panni, mudikkaradhu.
 * Orders / stock / bills ah PAAKKA mattum; inga irundhu edhaiyum maatha mudiyaadhu.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class DpCareService {

    static final int MAX_DAYS = 92;
    private static final Set<String> CALLS = Set.of("REACHED", "NO_ANSWER", "WRONG_NUMBER", "CALL_LATER");
    private static final Set<String> ISSUES = Set.of("SO orders not accepted", "Stock not received from SS", "Stock mismatch",
            "Billing problem", "Login or app problem", "Return pending", "Payment problem", "Product or price problem", "Other");

    public record CallIn(Long distributorId, String callStatus, String issueType, String remarks, String nextCall) {}

    private final DistributorRepository distributors;
    private final DpCareLogRepository logs;
    private final WarehouseRepository warehouses;
    private final EntityManager em;
    private final SecurityUtils securityUtils;

    public List<Map<String, Object>> list() {
        Map<Long, Object[]> pending = new HashMap<>();
        for (Object[] r : em.createQuery("SELECT o.distributor.id, COUNT(o), MIN(o.orderDate), COALESCE(SUM(o.orderTotal),0) " +
                "FROM PortalOrder o WHERE o.status = :s GROUP BY o.distributor.id", Object[].class)
                .setParameter("s", PortalOrderStatus.PENDING).getResultList()) pending.put((Long) r[0], r);
        Map<Long, Long> accepted = new HashMap<>();
        for (Object[] r : em.createQuery("SELECT o.distributor.id, COUNT(o) FROM PortalOrder o WHERE o.status = :s GROUP BY o.distributor.id", Object[].class)
                .setParameter("s", PortalOrderStatus.ACCEPTED).getResultList()) accepted.put((Long) r[0], (Long) r[1]);
        Map<Long, Object[]> stock = new HashMap<>();
        for (Object[] r : em.createQuery("SELECT w.distributor.id, SUM(w.quantity), SUM(CASE WHEN w.quantity > 0 THEN 1 ELSE 0 END) " +
                "FROM Warehouse w WHERE w.distributor IS NOT NULL GROUP BY w.distributor.id", Object[].class).getResultList()) stock.put((Long) r[0], r);
        Map<Long, Object> dues = new HashMap<>();
        for (Object[] r : em.createQuery("SELECT i.distributor.id, SUM(i.balanceAmount) FROM Invoice i WHERE i.invoiceLevel = :l " +
                "AND (i.invoiceStatus IS NULL OR UPPER(i.invoiceStatus) <> 'CANCELLED') GROUP BY i.distributor.id", Object[].class)
                .setParameter("l", InvoiceLevel.SUPER_STOCKIST_TO_DISTRIBUTOR).getResultList()) dues.put((Long) r[0], r[1]);
        Map<Long, DpCareLog> last = new HashMap<>();
        Map<Long, Integer> open = new HashMap<>();
        for (DpCareLog l : logs.findAllWithDistributor()) {
            last.put(l.getDistributor().getId(), l);
            if ("OPEN".equals(l.getIssueStatus())) open.merge(l.getDistributor().getId(), 1, Integer::sum);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Distributor d : distributors.findAll()) {
            if (!Boolean.TRUE.equals(d.getActive())) continue;
            Long id = d.getId();
            Object[] p = pending.get(id), s = stock.get(id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", d.getDistributorName());
            m.put("person", d.getContactPerson());
            m.put("mobile", d.getMobileNumber());
            m.put("area", d.getCity() != null && !d.getCity().isBlank() ? d.getCity() : d.getDistrict());
            m.put("ss", d.getSuperStockist() == null ? null : d.getSuperStockist().getSuperStockistName());
            m.put("pending", p == null ? 0 : p[1]);
            m.put("oldestPending", p == null ? null : p[2]);
            m.put("pendingValue", p == null ? BigDecimal.ZERO : p[3]);
            m.put("accepted", accepted.getOrDefault(id, 0L));
            m.put("stockQty", s == null ? 0 : s[1]);
            m.put("stockProducts", s == null ? 0 : s[2]);
            m.put("due", dues.getOrDefault(id, BigDecimal.ZERO));
            m.put("openIssues", open.getOrDefault(id, 0));
            m.put("last", last.containsKey(id) ? view(last.get(id)) : null);
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> detail(Long id) {
        Distributor d = distributors.findById(id).orElseThrow(() -> new ResourceNotFoundException("Distributor not found"));
        List<Map<String, Object>> orders = new ArrayList<>();
        for (PortalOrder o : em.createQuery("SELECT o FROM PortalOrder o WHERE o.distributor.id = :d AND o.status IN :s ORDER BY o.orderDate, o.id", PortalOrder.class)
                .setParameter("d", id).setParameter("s", List.of(PortalOrderStatus.PENDING, PortalOrderStatus.ACCEPTED)).getResultList()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", o.getOrderDate());
            m.put("shop", o.getShopName());
            m.put("so", o.getSoName());
            m.put("total", o.getOrderTotal());
            m.put("status", o.getStatus());
            orders.add(m);
        }
        List<Map<String, Object>> stock = new ArrayList<>();
        for (Warehouse w : warehouses.findByDistributorId(id)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("product", w.getProduct().getProductName());
            m.put("qty", w.getQuantity());
            stock.add(m);
        }
        stock.sort(Comparator.comparing(m -> String.valueOf(m.get("product"))));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", d.getId());
        out.put("name", d.getDistributorName());
        out.put("orders", orders);
        out.put("stock", stock);
        out.put("log", logs.findByDistributorIdOrderByIdDesc(id).stream().map(DpCareService::view).toList());
        return out;
    }

    public List<Map<String, Object>> report(LocalDate from, LocalDate to) {
        if (to.isBefore(from)) throw new BadRequestException("To date must be on or after From date");
        if (ChronoUnit.DAYS.between(from, to) > MAX_DAYS) throw new BadRequestException("Choose " + MAX_DAYS + " days or less");
        return logs.findBetween(from.atStartOfDay(), to.plusDays(1).atStartOfDay()).stream().map(l -> {
            Map<String, Object> m = view(l);
            Distributor d = l.getDistributor();
            m.put("dp", d.getDistributorName());
            m.put("mobile", d.getMobileNumber());
            m.put("ss", d.getSuperStockist() == null ? null : d.getSuperStockist().getSuperStockistName());
            return m;
        }).toList();
    }

    @Transactional
    public Map<String, Object> addCall(CallIn in) {
        if (in.distributorId() == null) throw new BadRequestException("Choose the DP");
        Distributor d = distributors.findById(in.distributorId()).orElseThrow(() -> new ResourceNotFoundException("Distributor not found"));
        if (in.callStatus() == null || !CALLS.contains(in.callStatus())) throw new BadRequestException("Choose the call status");
        String issue = blank(in.issueType());
        if (issue != null && !ISSUES.contains(issue)) throw new BadRequestException("Issue type is not valid");
        String remarks = text(in.remarks());
        if (issue != null && remarks == null) throw new BadRequestException("Write what the problem is in Remarks");
        LocalDate next = null;
        if (blank(in.nextCall()) != null) {
            try { next = LocalDate.parse(in.nextCall()); } catch (java.time.format.DateTimeParseException e) { throw new BadRequestException("Date is not valid"); }
            if (next.isBefore(LocalDate.now())) throw new BadRequestException("Next call date cannot be in the past");
        }
        if ("CALL_LATER".equals(in.callStatus()) && next == null) throw new BadRequestException("Choose the next call date");
        User me = securityUtils.getCurrentUser();
        return view(logs.save(DpCareLog.builder().distributor(d).callStatus(in.callStatus()).issueType(issue)
                .issueStatus(issue == null ? null : "OPEN").remarks(remarks).nextCall(next)
                .byUser(me.getUsername()).byName(me.getFullName()).build()));
    }

    @Transactional
    public Map<String, Object> resolve(Long id, String note) {
        DpCareLog l = logs.findById(id).orElseThrow(() -> new ResourceNotFoundException("Issue not found"));
        if (!"OPEN".equals(l.getIssueStatus())) throw new BadRequestException("This issue is not open");
        String n = text(note);
        if (n == null) throw new BadRequestException("Write how the issue was solved");
        l.setIssueStatus("RESOLVED");
        l.setResolution(n);
        l.setResolvedAt(LocalDateTime.now().withNano(0));
        l.setResolvedBy(securityUtils.getCurrentUser().getFullName());
        return view(logs.save(l));
    }

    private static Map<String, Object> view(DpCareLog l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.getId());
        m.put("call", l.getCallStatus());
        m.put("issue", l.getIssueType());
        m.put("issueStatus", l.getIssueStatus());
        m.put("remarks", l.getRemarks());
        m.put("next", l.getNextCall());
        m.put("by", l.getByName());
        m.put("at", l.getCreatedAt().withNano(0).toString());
        m.put("resolution", l.getResolution());
        m.put("resolvedBy", l.getResolvedBy());
        m.put("resolvedAt", l.getResolvedAt() == null ? null : l.getResolvedAt().toString());
        return m;
    }

    private static String blank(String s) { return s == null || s.isBlank() ? null : s.trim(); }

    private static String text(String s) {
        String t = blank(s);
        if (t != null && t.length() > 1000) throw new BadRequestException("1000 characters or less");
        return t;
    }
}
