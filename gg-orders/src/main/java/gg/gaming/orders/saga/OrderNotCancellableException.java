package gg.gaming.orders.saga;

import gg.gaming.orders.common.OrderStatus;

/** Thrown when a cancellation is requested for an order that is not CONFIRMED. */
public class OrderNotCancellableException extends RuntimeException {
  public OrderNotCancellableException(long orderId, OrderStatus status) {
    super("order " + orderId + " cannot be cancelled from " + status);
  }
}
