package top.hetaoawa.astra.api;

/** A temporary media handle scoped to the target conversation. TTL is expressed in seconds. */
public record MediaUploadResult(String fileInfo, long ttl, ChatRef target) {
  public enum Type {
    IMAGE(1),
    VIDEO(2),
    VOICE(3),
    FILE(4);

    private final int value;

    Type(int value) {
      this.value = value;
    }

    public int value() {
      return value;
    }
  }
}
