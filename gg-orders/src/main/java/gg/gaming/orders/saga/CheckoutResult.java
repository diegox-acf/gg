package gg.gaming.orders.saga;

import gg.gaming.orders.common.OrderStatus;

/**
 * Outcome of {@link SagaOrchestrator#begin}. {@code clientSecret} is non-null only while the order
 * is in PAYING — it is handed to the browser to confirm the card with Stripe Elements (ADR-021),
 * and a repeated request gets the same one. It is {@code null} once the checkout failed or settled.
 */
public record CheckoutResult(long orderId, OrderStatus status, String clientSecret) {}
