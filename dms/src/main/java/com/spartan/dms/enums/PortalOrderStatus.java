package com.spartan.dms.enums;

/*
 * Staff portal la SO edutha order oda status (DMS la DP maathuvaaru).
 *   PENDING   -> SO order pottaachu, DP innum paakala
 *   ACCEPTED  -> DP accept pannitaaru
 *   BILLED    -> DP DMS la shop ku bill pottaachu (invoice link aagidum)
 *   DELIVERED -> shop ku deliver aagiduchu
 *   REJECTED  -> DP reject pannitaaru (reason irukkum)
 *   CANCELLED -> SO / Admin portal la cancel pannitaanga
 */
public enum PortalOrderStatus {
    PENDING,
    ACCEPTED,
    BILLED,
    DELIVERED,
    REJECTED,
    CANCELLED
}
