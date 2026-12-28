package gg.gaming.orders.admin;

/** Bad admin query parameter or header → HTTP 400. */
class InvalidAdminQueryException extends RuntimeException {
  InvalidAdminQueryException(String message) {
    super(message);
  }
}
