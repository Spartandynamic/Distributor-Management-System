package com.spartan.dms.entity;

import com.spartan.dms.enums.PortalOrderStatus;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/*
 * Staff portal (stafflogin) la SO edukkura order. Portal server idha DMS ku
 * anuppum; DP DMS la paathu accept / reject / bill / deliver pannuvaaru.
 * Status maarina udane portal sync API vazhiya thirumba eduthukkum.
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "portal_orders", indexes = {
        @Index(name = "idx_portal_order_distributor", columnList = "distributor_id"),
        @Index(name = "idx_portal_order_status", columnList = "status"),
        @Index(name = "idx_portal_order_updated", columnList = "updated_at"),
})
public class PortalOrder extends BaseEntity {

    @Version
    @Column(name = "version")
    private Long version;

    // Portal side order id — orey order rendu thadava vandhaa duplicate aagaadhu.
    @Column(name = "portal_order_id", nullable = false, unique = true, length = 80)
    private String portalOrderId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "distributor_id", nullable = false)
    private Distributor distributor;

    // DMS shop — bill podumbodhu set aagum (or match aana udane).
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "shop_id")
    private Shop shop;

    @Column(name = "portal_shop_id", length = 80)
    private String portalShopId;

    @Column(name = "shop_name", nullable = false, length = 150)
    private String shopName;

    @Column(name = "shop_owner", length = 100)
    private String shopOwner;

    @Column(name = "shop_mobile", length = 15)
    private String shopMobile;

    @Column(name = "shop_address", length = 255)
    private String shopAddress;

    @Column(name = "so_code", length = 40)
    private String soCode;

    @Column(name = "so_name", length = 100)
    private String soName;

    @Column(name = "so_mobile", length = 15)
    private String soMobile;

    @Column(name = "order_date", nullable = false)
    private LocalDate orderDate;

    // SO order amount (portal kanakku). Bill amount thaniya billedAmount la.
    @Column(name = "order_total", precision = 12, scale = 2)
    private BigDecimal orderTotal;

    @Column(name = "remarks", length = 500)
    private String remarks;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private PortalOrderStatus status = PortalOrderStatus.PENDING;

    @Column(name = "dp_note", length = 500)
    private String dpNote;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "invoice_id")
    private Invoice invoice;

    @Column(name = "billed_amount", precision = 12, scale = 2)
    private BigDecimal billedAmount;

    @Column(name = "accepted_at")
    private LocalDateTime acceptedAt;

    @Column(name = "billed_at")
    private LocalDateTime billedAt;

    @Column(name = "delivered_at")
    private LocalDateTime deliveredAt;

    @Column(name = "closed_at")
    private LocalDateTime closedAt;

    // Bill photo (proof): DP DMS la bill podaama kai bill pottaa andha bill oda photo.
    @Column(name = "bill_photo_path", length = 255)
    private String billPhotoPath;

    @Column(name = "bill_photo_name", length = 150)
    private String billPhotoName;

    @Column(name = "bill_photo_type", length = 50)
    private String billPhotoType;

    @Column(name = "bill_photo_by", length = 100)
    private String billPhotoBy;

    @Column(name = "bill_photo_at")
    private LocalDateTime billPhotoAt;

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("id ASC")
    @Builder.Default
    private List<PortalOrderItem> items = new ArrayList<>();
}
