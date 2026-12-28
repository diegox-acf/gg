package gg.gaming.orders.admin;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Body of {@code POST /admin/orders/{id}/cancel}. */
public record CancelOrderRequest(@NotBlank @Size(max = 500) String reason) {}
