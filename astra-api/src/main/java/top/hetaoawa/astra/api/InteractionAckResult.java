package top.hetaoawa.astra.api;

/** The outcome of submitting the plugin-selected result to QQ. */
public record InteractionAckResult(Status status, ApiResponse response, Throwable failure) {
  public enum Status {
    CONFIRMED,
    DUPLICATE,
    FAILED
  }

  public enum Code {
    SUCCESS(0),
    FAILURE(1),
    TOO_FREQUENT(2),
    DUPLICATE(3),
    NO_PERMISSION(4),
    ADMIN_ONLY(5);

    private final int value;

    Code(int value) {
      this.value = value;
    }

    public int value() {
      return value;
    }
  }
}
