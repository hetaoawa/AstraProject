package top.hetaoawa.astra.qq;

import java.util.*;

public final class QqErrorCodes {
  private QqErrorCodes() {}

  public static final String TOKEN_EXPIRED = "40011027";
  public static final String MISSING = "40011028";
  public static final String INVALID_QUERY = "40011036";
  public static final Set<String> NOT_MEMBER = Set.of("40034101", "40054003");
  public static final Set<String> NOT_FRIEND = Set.of("40054004", "40184001", "40181001");
  public static final String USER_DAILY_LIMIT = "40034145";
  public static final String GROUP_DAILY_LIMIT = "40034146";
  public static final String USER_REJECTED = "40054013";
  public static final String GROUP_PROACTIVE_DISABLED = "40034105";
  public static final Set<String> STREAM = Set.of("40054014", "40054015", "40111001",
      "40111002", "40111003", "40113001", "40113002", "40113003", "40113004");

  public static String code(Map<String, Object> data) {
    return QqJson.string(data.getOrDefault("err_code", data.get("code")));
  }

  public static boolean server(String code) {
    return code != null && code.matches("5[0-9]{7}");
  }
}
