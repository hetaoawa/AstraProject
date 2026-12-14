package top.hetaoawa.astra.api;

/** A reusable Markdown image returned by QQ. TTL is expressed in seconds. */
public record MediaImageResult(String imageId, String mediaUri, Long ttl) {}
