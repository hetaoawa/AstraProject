package top.hetaoawa.astra.runtime;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.regex.*;

final class MediaRkey {
  private static final String HOST = "multimedia.nt.qq.com.cn";
  private static final Pattern VALUE =
      Pattern.compile("(?:[a-zA-Z0-9._~!$()*+,;=:@/-]|%[a-fA-F0-9]{2})++");

  enum Scope { PRIVATE, GROUP }

  record Extracted(Scope scope, String rkey) {
    @Override
    public String toString() {
      return "Extracted[redacted]";
    }
  }

  private MediaRkey() {}

  static boolean isValidRkey(String key) {
    return key != null && VALUE.matcher(key).matches();
  }

  private record Span(Scope scope, int start, int end) {}

  private static Span locate(String url) {
    if (url == null) return null;
    try {
      URI uri = new URI(url);
      String scheme = uri.getScheme();
      String authority = uri.getRawAuthority();
      if (!HOST.equalsIgnoreCase(uri.getHost()) || !"/download".equals(uri.getRawPath()))
        return null;
      if (scheme != null && !"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
        return null;
      if (!HOST.equalsIgnoreCase(authority)
          && (scheme == null
              || !(HOST + ("https".equalsIgnoreCase(scheme) ? ":443" : ":80"))
                  .equalsIgnoreCase(authority))) return null;
      String query = uri.getRawQuery();
      if (query == null) return null;
      Scope scope = null;
      int start = -1, end = -1;
      int offset = url.indexOf('?') + 1;
      for (String part : query.split("&")) {
        int percent = part.indexOf('%');
        int equals = part.indexOf('=');
        if (percent >= 0 && (equals < 0 || percent < equals)) {
          String name = equals < 0 ? part : part.substring(0, equals);
          String decoded = URLDecoder.decode(name, StandardCharsets.UTF_8);
          if (decoded.equals("appid") || decoded.equals("rkey")) return null;
        }
        if (part.startsWith("appid=")) {
          if (scope != null) return null;
          scope = switch (part.substring(6)) {
            case "1406" -> Scope.PRIVATE;
            case "1407" -> Scope.GROUP;
            default -> null;
          };
          if (scope == null) return null;
        }
        if (part.equals("appid") || part.equals("rkey")) return null;
        if (part.startsWith("rkey=")) {
          if (start >= 0 || !isValidRkey(part.substring(5))) return null;
          start = offset + 5;
          end = offset + part.length();
        }
        offset += part.length() + 1;
      }
      return scope == null || start < 0 ? null : new Span(scope, start, end);
    } catch (URISyntaxException ignored) {
      return null;
    }
  }

  static Extracted extract(String url) {
    var span = locate(url);
    return span == null ? null : new Extracted(span.scope, url.substring(span.start, span.end));
  }

  static String replace(String url, MediaRkeyCache.Snapshot snapshot) {
    var span = locate(url);
    if (span == null) return url;
    var entry = span.scope == Scope.PRIVATE ? snapshot.privateEntry() : snapshot.groupEntry();
    if (entry == null) return url;
    String key = entry.rkey();
    return !isValidRkey(key) || key.equals(url.substring(span.start, span.end))
        ? url
        : url.substring(0, span.start) + key + url.substring(span.end);
  }
}
