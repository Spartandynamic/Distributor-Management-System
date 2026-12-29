# Staff portal ⇄ DMS: SO order flow

**Who logs in where**
- DMS (dms.spartandynamic.com): Admin, Super Stockist, **Distributor (DP)**
- Staff portal (stafflogin.spartandynamic.com): Admin, Owner, RSM, RM, ASM, SO. **No DP login.**

**Flow**
1. The portal reads the DP list from DMS (`/sync/distributors`). DPs are not added separately in the portal.
2. An SO takes an order in the portal. The portal server POSTs it to DMS (`/sync/orders`) and it shows in the DP's **SO Orders** page as `PENDING`.
3. In DMS the DP can **Accept**, **Reject** (with a reason), **Bill** (creates a normal DMS Distributor → Shop invoice; the DP can cut quantities) or mark it **Delivered**.
4. The portal polls `/sync/orders/changes?since=…` every 1–2 minutes. It updates the order status, bill number, bill amount (= **Secondary**) and payment status.
5. The portal polls `/sync/primary?since=…` for SS → DP bills (= **Primary**).

## Auth

Calls come only from the portal **server**, never from the browser:

```
X-Portal-Key: <PORTAL_INTEGRATION_KEY>   (same value in DMS env and in the portal's DMS_PORTAL_KEY)
```

`X-Portal-Phone` is **not** needed for `/sync/*`. If the key is empty or shorter than 16 characters, the link is OFF.

Base: `https://dms.spartandynamic.com/api/v1/integration/portal/sync`

| Method | Path | What |
|---|---|---|
| GET | `/distributors` | All DMS DPs: `id, distributorName, contactPerson, mobileNumber, city, district, address, active, superStockistId, superStockistName` |
| GET | `/products` | Active DMS products: `id, productCode, productName, unit, mrp, sellingPrice (shop price), distributorPrice, gstPercentage` |
| POST | `/orders` | Send an SO order (body below). The same `portalOrderId` again: updates the order while it is PENDING, otherwise it is ignored |
| POST | `/orders/{portalOrderId}/cancel` | `{ "reason": "…" }`. Only works before the DP bills it |
| GET | `/orders/changes?since=2026-12-02T10:00:00` | Orders changed after that time (status or bill/payment changes) |
| GET | `/orders/lookup?ids=ORD1,ORD2` | Fetch specific orders |
| POST | `/shops/distributor` | `[{ "portalShopId", "shopMobile", "distributorId" }]`. Shop changed to another DP in the portal: moves the DMS shop too. Never creates a shop |
| GET | `/primary?since=…` | SS → DP bills (Primary) changed after that time |
| GET | `/dp-stock?from=2026-12-28` | Pieces each DP received from the SS (bills, transfers; returns are minus), one row per DP + product + voucher, for entries made in DMS on or after `from`. Deleted bills disappear. DP → shop bills are not included |

### POST /orders body

```json
{
  "portalOrderId": "ORD-20261202-0007",
  "distributorId": 12,
  "distributorMobile": "9940767600",
  "portalShopId": "SH-331",
  "shopName": "Murugan Stores",
  "shopOwner": "Murugan",
  "shopMobile": "9876543210",
  "shopAddress": "Main Road, Sankarankovil",
  "soCode": "SO001", "soName": "MUTHUSELVAM", "soMobile": "9xxxxxxxxx",
  "orderDate": "2026-12-02",
  "orderTotal": 1840.00,
  "remarks": "Deliver before Friday",
  "items": [
    { "productId": 5, "productCode": "BR-CASH-250", "productName": "Cashew 250g", "quantity": 4, "unitPrice": 310.00 }
  ]
}
```

- Send either `distributorId` (from `/distributors`) or `distributorMobile`.
- For items, sending the DMS `productId` is best. Otherwise DMS matches on `productCode` or an exact `productName`. If nothing matches, the DP picks the product while billing.
- The shop is matched to a DMS shop by `shopMobile`. If none exists, DMS creates the shop when the DP bills (a valid 10-digit mobile is needed).

### Order object (changes / lookup / POST response)

`id, portalOrderId, status (PENDING|ACCEPTED|BILLED|DELIVERED|REJECTED|CANCELLED), distributorId, distributorName, shopId, shopName, soCode, soName, orderDate, orderTotal, dpNote (reject reason / DP note), invoiceId, invoiceNumber, invoiceDate, billedAmount, paidAmount, returnedAmount, balanceAmount, paymentStatus, invoiceStatus, invoiceItems[{productName, quantity, unitPrice, gstPercentage, totalAmount}], acceptedAt, billedAt, deliveredAt, closedAt, updatedAt, items[{id, productId, productName, quantity, unitPrice, billedQuantity}], hasBillPhoto, billPhotoBy, billPhotoAt`

Keep the largest `updatedAt` you have seen and send it as the next `since`. Send `since` a little earlier (about 5 seconds) so no change is missed. Updates are idempotent, so receiving the same order twice is fine.
