package com.spartan.dms.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "portal_order_items")
public class PortalOrderItem extends BaseEntity {

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", nullable = false)
    private PortalOrder order;

    // DMS product. Portal DMS product id anuppalanaa null — DP bill podumbodhu select pannuvaaru.
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id")
    private Product product;

    @Column(name = "product_name", nullable = false, length = 150)
    private String productName;

    @Column(name = "quantity", nullable = false)
    private Integer quantity;

    // SO potta rate (shop price). Bill la DMS price dhaan use aagum.
    @Column(name = "unit_price", precision = 12, scale = 2)
    private BigDecimal unitPrice;

    // DP bill la potta qty (kuraichu bill pannalaam).
    @Column(name = "billed_quantity")
    private Integer billedQuantity;
}
