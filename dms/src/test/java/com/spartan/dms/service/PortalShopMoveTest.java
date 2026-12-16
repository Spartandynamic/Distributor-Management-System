package com.spartan.dms.service;

import com.spartan.dms.entity.*;
import com.spartan.dms.enums.PortalOrderStatus;
import com.spartan.dms.repository.*;
import com.spartan.dms.service.PortalOrderService.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Portal la shop DP maarunaa DMS shop / PENDING order pudhu DP ku maaranum. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PortalShopMoveTest {

    @Mock PortalOrderRepository orderRepository;
    @Mock DistributorRepository distributorRepository;
    @Mock ProductRepository productRepository;
    @Mock ShopRepository shopRepository;
    @Mock InvoiceRepository invoiceRepository;
    @Mock InvoiceItemRepository invoiceItemRepository;
    @Mock InvoiceService invoiceService;
    @Mock NotificationService notificationService;
    @Mock AuditLogService auditLogService;
    @Mock com.spartan.dms.security.SecurityUtils securityUtils;
    @Mock UserRepository userRepository;
    @Mock RoleRepository roleRepository;
    @InjectMocks PortalOrderService service;

    Distributor varsha, rpp;
    Shop shop;

    @BeforeEach
    void setUp() {
        varsha = dp(71L, "Varsha");
        rpp = dp(75L, "Rpp");
        shop = Shop.builder().shopName("Sri Sabari").mobileNumber("9000000003").distributor(varsha)
                .remarks("From staff portal shop list (s1, SO arul)").build();
        shop.setId(5L);
        when(shopRepository.findByRemarksContaining("From staff portal shop list (s1,")).thenReturn(List.of(shop));
        when(shopRepository.findFirstByMobileNumber("9000000003")).thenReturn(Optional.of(shop));
        when(orderRepository.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private Distributor dp(Long id, String name) {
        Distributor d = new Distributor();
        d.setId(id);
        d.setDistributorName(name);
        when(distributorRepository.findById(id)).thenReturn(Optional.of(d));
        return d;
    }

    @Test
    void shopMovesToNewDp() {
        Map<String, Object> r = service.moveShops(List.of(new ShopDistributor("s1", "9000000003", 75L))).getData();
        assertEquals(1, r.get("moved"));
        assertSame(rpp, shop.getDistributor());
        assertEquals(1, service.moveShops(List.of(new ShopDistributor("s1", "9000000003", 75L))).getData().get("same"));
        verify(shopRepository, times(1)).save(shop);
    }

    @Test
    void anotherPortalShopWithSameMobileIsNotTouched() {
        Map<String, Object> r = service.moveShops(List.of(new ShopDistributor("s2", "9000000003", 75L))).getData();
        assertEquals(1, r.get("skipped"));
        assertSame(varsha, shop.getDistributor());
    }

    private OrderView push(PortalOrderStatus st) {
        PortalOrder o = PortalOrder.builder().portalOrderId("o1").status(st).shopName("Sri Sabari")
                .distributor(varsha).shop(shop).items(new ArrayList<>()).build();
        o.setId(9L);
        when(orderRepository.findByPortalOrderId("o1")).thenReturn(Optional.of(o));
        return service.receiveFromPortal(new PortalOrderPush("o1", 75L, null, "s1", "Sri Sabari", null, "9000000003",
                null, "SO1", "Arul", null, null, null, null,
                List.of(new PushItem(null, null, "FULL CASHEW (100GM)", 3, new BigDecimal("111.9"))))).getData();
    }

    @Test
    void pendingOrderMovesAndDropsOldDpShopLink() {
        OrderView v = push(PortalOrderStatus.PENDING);
        assertEquals(75L, v.distributorId());
        assertNull(v.shopId());
        verify(notificationService).notify(any(), eq(75L), eq("New SO order"), any(), any(), any());
        verify(notificationService).notify(any(), eq(71L), eq("SO order moved"), any(), any(), any());
    }

    @Test
    void acceptedOrderIsNotMoved() {
        assertEquals(71L, push(PortalOrderStatus.ACCEPTED).distributorId());
    }
}
