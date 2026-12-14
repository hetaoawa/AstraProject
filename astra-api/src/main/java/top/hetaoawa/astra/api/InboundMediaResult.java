package top.hetaoawa.astra.api;

/** A bounded media response. No source URLs or credentials are included. */
public record InboundMediaResult(
    byte[] bytes, String contentType, int status, InboundAttachment.Variant variant) {
  public InboundMediaResult {
    bytes = bytes.clone();
  }

  @Override
  public byte[] bytes() {
    return bytes.clone();
  }
}
