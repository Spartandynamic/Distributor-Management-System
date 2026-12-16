package com.spartan.dms.dto;

import java.util.List;

/**
 * Stock physically with a Super Stockist, entered by Admin without a bill.
 * quantity is the NEW total on hand; previousQuantity is what the screen
 * showed, so a bill made in between is never overwritten.
 */
public record StockCountRequest(List<Line> items) {
    public record Line(Long productId, Integer quantity, Integer previousQuantity) {}
}
