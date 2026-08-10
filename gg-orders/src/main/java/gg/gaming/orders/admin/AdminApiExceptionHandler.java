package gg.gaming.orders.admin;

import gg.gaming.orders.payment.PaymentGatewayException;
import gg.gaming.orders.saga.OrderNotCancellableException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps admin-API errors to {@code {"error": "..."}} responses (scoped to the admin package). {@code
 * MethodArgumentNotValidException} (bean validation, e.g. a blank {@code reason}) is already mapped
 * to 400 globally by {@code order.web.GlobalExceptionHandler} — not duplicated here.
 */
@RestControllerAdvice(basePackageClasses = AdminApiExceptionHandler.class)
class AdminApiExceptionHandler {

  @ExceptionHandler(AdminForbiddenException.class)
  ResponseEntity<Map<String, String>> onForbidden(AdminForbiddenException e) {
    return error(HttpStatus.FORBIDDEN, e.getMessage());
  }

  @ExceptionHandler(InvalidAdminQueryException.class)
  ResponseEntity<Map<String, String>> onInvalidQuery(InvalidAdminQueryException e) {
    return error(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(OrderNotCancellableException.class)
  ResponseEntity<Map<String, String>> onNotCancellable(OrderNotCancellableException e) {
    return error(HttpStatus.CONFLICT, e.getMessage());
  }

  @ExceptionHandler(PaymentGatewayException.class)
  ResponseEntity<Map<String, String>> onGatewayError(PaymentGatewayException e) {
    return error(HttpStatus.BAD_GATEWAY, "refund could not be submitted");
  }

  private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
    return ResponseEntity.status(status).body(Map.of("error", message));
  }
}
