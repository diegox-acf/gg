package gg.gaming.orders.audit;

/** Who made a change: an admin as forwarded by the BFF (ADR-022), or the service itself. */
public record Actor(String id, String email) {

  /** For outcomes nobody asked for directly, such as Stripe reporting on a refund. */
  public static final Actor SYSTEM = new Actor("system", null);
}
