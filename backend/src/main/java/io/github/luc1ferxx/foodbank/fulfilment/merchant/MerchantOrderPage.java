package io.github.luc1ferxx.foodbank.fulfilment.merchant;


import java.util.List;


/** Waiting count covers all visible PAID orders at the restaurant, regardless of page or filter. */
public record MerchantOrderPage(List<MerchantOrderDto> orders, long waitingCount, String nextCursor) {
}
