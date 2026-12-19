// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Casdoor 直连客户端：设备码登录 + 用户查询。
 *
 * <p>所有 HTTP 调用都带 deadline；token 只留在内存，绝不写日志。用户查询带 TTL 缓存与熔断， Casdoor 故障时已缓存用户继续可用，冷用户由调用方按
 * fail-open 决策。
 */
public final class CasdoorClient implements AutoCloseable {

  private static final String DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";
  private static final int FAILURE_THRESHOLD = 3;
  private static final long CIRCUIT_OPEN_MILLIS = 30_000L;

  private final String endpoint;
  private final String clientId;
  private final String clientSecret;
  private final String organization;
  private final Duration timeout;
  private final Duration authorizeTimeout;
  private final HttpClient http;

  private final Map<String, CachedUser> users = new ConcurrentHashMap<>();
  private final long userCacheTtlMillis;
  private volatile String m2mToken;
  private volatile long m2mTokenDeadline;
  private final Object tokenLock = new Object();
  private final Object circuitLock = new Object();
  private volatile int failures;
  private volatile long openUntil;

  private record CachedUser(CasdoorUser user, long expiresAtMillis) {}

  public CasdoorClient(PluginConfig config) {
    this.endpoint = stripTrailingSlash(config.casdoorEndpoint());
    this.clientId = config.clientId();
    this.clientSecret = config.clientSecret();
    this.organization = config.organization();
    this.timeout = Duration.ofMillis(config.timeoutMillis());
    this.authorizeTimeout = Duration.ofMillis(config.authorizeTimeoutMillis());
    this.userCacheTtlMillis = config.userCacheTtlSeconds() * 1000L;
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(Math.min(config.timeoutMillis(), 5000)))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
  }

  /** 发起设备码登录；只把 user_code 与验证地址交给玩家，device_code 留在内部。 */
  public DeviceLoginInfo beginDeviceLogin() throws CasdoorException {
    String body = formOf("client_id", clientId, "scope", "openid profile email");
    JsonObject json = postForm("/api/device-auth", body, authorizeTimeout, false, false);
    try {
      return new DeviceLoginInfo(
          requiredString(json, "device_code"),
          requiredString(json, "user_code"),
          requiredString(json, "verification_uri"),
          intOr(json, "expires_in", 120),
          Math.max(1, intOr(json, "interval", 5)));
    } catch (RuntimeException error) {
      throw new CasdoorException("Casdoor 返回的 device code 不完整", error);
    }
  }

  /**
   * 轮询一次设备码状态。
   *
   * <p>authorization_pending / slow_down 是正常等待状态，返回 PENDING；成功时解析 JWT 身份并取回 用户资料；拒绝/过期返回对应状态。
   */
  public DeviceLoginState deviceLoginStatus(DeviceLoginInfo info) throws CasdoorException {
    String body =
        formOf(
            "grant_type", DEVICE_GRANT,
            "device_code", info.deviceCode(),
            "client_id", clientId);
    JsonObject json = postForm("/api/login/oauth/access_token", body, timeout, false, true);
    String error = stringOr(json, "error");
    if (!error.isEmpty()) {
      return switch (error) {
        case "authorization_pending" -> DeviceLoginState.pending();
        case "slow_down" -> DeviceLoginState.pending();
        case "access_denied", "authorization_denied" ->
            DeviceLoginState.failed(DeviceLoginState.State.DENIED, "玩家拒绝了本次登录");
        case "expired_token" ->
            DeviceLoginState.failed(DeviceLoginState.State.EXPIRED, "登录已过期，请重试");
        default -> throw new CasdoorException("Casdoor device 错误：" + error);
      };
    }
    String accessToken = stringOr(json, "access_token");
    if (accessToken.isEmpty()) {
      throw new CasdoorException("Casdoor 未返回 access_token");
    }
    CasdoorUser user = resolveUserFromToken(accessToken);
    return DeviceLoginState.approved(user);
  }

  /** 从 device token 的 JWT 声明里取 owner/name，再走缓存的 get-user 拿完整资料。 */
  private CasdoorUser resolveUserFromToken(String accessToken) throws CasdoorException {
    JsonObject claims = jwtClaims(accessToken);
    String owner = stringOr(claims, "owner");
    if (owner.isEmpty()) {
      owner = stringOr(claims, "organization");
    }
    if (owner.isEmpty()) {
      owner = organization;
    }
    String name = stringOr(claims, "preferred_username");
    if (name.isEmpty()) {
      name = stringOr(claims, "name");
    }
    String sub = stringOr(claims, "sub");
    String userId = !owner.isEmpty() && !name.isEmpty() ? owner + "/" + name : sub;
    if (userId.isEmpty()) {
      throw new CasdoorException("device token 里没有可用的用户标识");
    }
    CasdoorUser user = getUser(userId);
    // JWT claims 里的属性也并入：管理员把 is_dev 放进 token claim 时同样生效。
    return mergeClaims(user, claims);
  }

  /** 把 JWT 声明里的标量值并入用户属性（不覆盖 get-user 已有的同名字段值）。 */
  private static CasdoorUser mergeClaims(CasdoorUser user, JsonObject claims) {
    CasdoorUser.Builder builder =
        CasdoorUser.builder()
            .userId(user.userId())
            .uuid(user.uuid())
            .name(user.name())
            .displayName(user.displayName())
            .emailVerified(user.emailVerified())
            .forbidden(user.forbidden());
    user.attributes().forEach(builder::attributes);
    for (Map.Entry<String, JsonElement> entry : claims.entrySet()) {
      if (entry.getValue().isJsonPrimitive()) {
        builder.attribute(entry.getKey(), entry.getValue().getAsString());
      }
    }
    return builder.build();
  }

  /** 按 Casdoor 用户 id（owner/name）取用户资料，带 TTL 缓存。 */
  public CasdoorUser getUser(String userId) throws CasdoorException {
    long now = System.currentTimeMillis();
    CachedUser hit = users.get(userId);
    if (hit != null && hit.expiresAtMillis() > now) {
      return hit.user();
    }
    ensureCircuit();
    String token = accessToken();
    String url = endpoint + "/api/get-user?id=" + encode(userId);
    JsonObject json = getJson(url, token, timeout);
    JsonElement data = json.get("data");
    if (data == null || !data.isJsonObject()) {
      recordFailure();
      throw new CasdoorException("Casdoor 没有返回用户资料");
    }
    JsonObject obj = data.getAsJsonObject();
    CasdoorUser user = parseUser(obj, userId);
    recordSuccess();
    if (userCacheTtlMillis > 0) {
      users.put(userId, new CachedUser(user, now + userCacheTtlMillis));
    }
    return user;
  }

  /** 解析 M2M token（client_credentials）；客户端凭据只用于换取 token，绝不外泄。 */
  private synchronized String accessToken() throws CasdoorException {
    long now = System.currentTimeMillis();
    if (m2mToken != null && now < m2mTokenDeadline) {
      return m2mToken;
    }
    String body =
        formOf(
            "grant_type", "client_credentials",
            "client_id", clientId,
            "client_secret", clientSecret);
    JsonObject json =
        postForm("/api/login/oauth/access_token", body, authorizeTimeout, false, false);
    String token = stringOr(json, "access_token");
    if (token.isEmpty()) {
      throw new CasdoorException("Casdoor 未返回 M2M access_token");
    }
    int expiresIn = intOr(json, "expires_in", 3600);
    m2mToken = token;
    m2mTokenDeadline = now + Math.max(30_000L, expiresIn * 1000L - 60_000L);
    return token;
  }

  // ------------------------------------------------------------------ HTTP

  private JsonObject getJson(String url, String bearer, Duration deadline) throws CasdoorException {
    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(deadline)
            .header("Authorization", "Bearer " + bearer)
            .header("Accept", "application/json")
            .GET()
            .build();
    return send(request, deadline, false);
  }

  private JsonObject postForm(
      String path, String body, Duration deadline, boolean authenticated, boolean allowErrorBody)
      throws CasdoorException {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder()
            .uri(URI.create(endpoint + path))
            .timeout(deadline)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    if (authenticated) {
      builder.header("Authorization", "Bearer " + accessToken());
    }
    return send(builder.build(), deadline, allowErrorBody);
  }

  private JsonObject send(HttpRequest request, Duration deadline, boolean allowErrorBody)
      throws CasdoorException {
    HttpResponse<String> response;
    try {
      response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (IOException error) {
      throw new CasdoorException("Casdoor 请求失败：" + error.getClass().getSimpleName(), error);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new CasdoorException("Casdoor 请求被中断", error);
    }
    int status = response.statusCode();
    if (status >= 400 && !allowErrorBody) {
      recordFailure();
      throw new CasdoorException("Casdoor 返回 HTTP " + status);
    }
    JsonObject json;
    try {
      JsonElement parsed = JsonParser.parseString(response.body());
      json = parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
    } catch (RuntimeException error) {
      recordFailure();
      throw new CasdoorException("Casdoor 返回的不是合法 JSON", error);
    }
    String statusText = stringOr(json, "status");
    if ("error".equalsIgnoreCase(statusText) && !allowErrorBody) {
      String msg = stringOr(json, "msg");
      recordFailure();
      throw new CasdoorException("Casdoor 返回错误：" + (msg.isEmpty() ? "未知错误" : msg));
    }
    recordSuccess();
    return json;
  }

  // ------------------------------------------------------------------ 熔断

  private void ensureCircuit() throws CasdoorException {
    if (System.currentTimeMillis() < openUntil) {
      throw new CasdoorException("Casdoor 熔断中，暂时跳过请求");
    }
  }

  private void recordSuccess() {
    synchronized (circuitLock) {
      failures = 0;
      openUntil = 0L;
    }
  }

  private void recordFailure() {
    synchronized (circuitLock) {
      failures++;
      if (failures >= FAILURE_THRESHOLD) {
        openUntil = System.currentTimeMillis() + CIRCUIT_OPEN_MILLIS;
        failures = 0;
      }
    }
  }

  // ------------------------------------------------------------------ 解析

  static CasdoorUser parseUser(JsonObject obj, String fallbackId) {
    String id = stringOr(obj, "id");
    if (id.isEmpty()) {
      id = fallbackId;
    }
    String uuid = id.contains("/") ? "" : id;
    String name = stringOr(obj, "name");
    String displayName = stringOr(obj, "displayName");
    if (displayName.isEmpty()) {
      displayName = name;
    }
    boolean emailVerified = boolOr(obj, "emailVerified", false);
    boolean forbidden = boolOr(obj, "isForbidden", false) || boolOr(obj, "isDeleted", false);

    CasdoorUser.Builder builder =
        CasdoorUser.builder()
            .userId(id)
            .uuid(uuid)
            .name(name)
            .displayName(displayName)
            .emailVerified(emailVerified)
            .forbidden(forbidden);

    // 顶层标量字段全部作为属性（自定义字段如 is_dev 若被加到用户顶层即可命中）。
    for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
      if (entry.getValue().isJsonPrimitive()) {
        builder.attribute(entry.getKey(), entry.getValue().getAsString());
      }
    }
    // properties 映射里的键值也作为属性。
    JsonElement propsEl = obj.get("properties");
    if (propsEl != null && propsEl.isJsonObject()) {
      for (Map.Entry<String, JsonElement> entry : propsEl.getAsJsonObject().entrySet()) {
        if (entry.getValue().isJsonPrimitive()) {
          builder.attribute(entry.getKey(), entry.getValue().getAsString());
        }
      }
    }
    // 数组类字段（groups / roles）按元素收集；roles 元素可能是 {name:...} 对象。
    builder.attributes("groups", array(obj, "groups"));
    builder.attributes("roles", objectNames(obj, "roles"));
    return builder.build();
  }

  private static Set<String> objectNames(JsonObject obj, String key) {
    Set<String> result = new LinkedHashSet<>();
    JsonElement el = obj.get(key);
    if (el == null || !el.isJsonArray()) {
      return result;
    }
    for (JsonElement item : el.getAsJsonArray()) {
      if (item.isJsonObject()) {
        String name = stringOr(item.getAsJsonObject(), "name");
        if (!name.isEmpty()) {
          result.add(name);
        }
      } else if (item.isJsonPrimitive()) {
        result.add(item.getAsString());
      }
    }
    return result;
  }

  /** 只解 JWT payload 取身份声明；签名由 HTTPS + 直连 Casdoor 保证。 */
  static JsonObject jwtClaims(String token) throws CasdoorException {
    String[] parts = token.split("\\.");
    if (parts.length < 2) {
      throw new CasdoorException("Casdoor token 格式非法");
    }
    try {
      String payload = parts[1];
      String padded = payload + "=".repeat((4 - payload.length() % 4) % 4);
      byte[] decoded = Base64.getUrlDecoder().decode(padded);
      JsonElement parsed = JsonParser.parseString(new String(decoded, StandardCharsets.UTF_8));
      return parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
    } catch (RuntimeException error) {
      throw new CasdoorException("解析 Casdoor token 失败", error);
    }
  }

  private static Set<String> array(JsonObject obj, String key) {
    JsonElement el = obj.get(key);
    Set<String> result = new LinkedHashSet<>();
    if (el == null || !el.isJsonArray()) {
      return result;
    }
    JsonArray arr = el.getAsJsonArray();
    for (JsonElement item : arr) {
      if (item.isJsonPrimitive()) {
        result.add(item.getAsString());
      }
    }
    return result;
  }

  private static String stringOr(JsonObject obj, String key) {
    JsonElement el = obj.get(key);
    if (el == null || !el.isJsonPrimitive()) {
      return "";
    }
    return el.getAsString();
  }

  private static boolean boolOr(JsonObject obj, String key, boolean fallback) {
    JsonElement el = obj.get(key);
    if (el == null || !el.isJsonPrimitive()) {
      return fallback;
    }
    String value = el.getAsString();
    if ("true".equalsIgnoreCase(value)) {
      return true;
    }
    if ("false".equalsIgnoreCase(value)) {
      return false;
    }
    return fallback;
  }

  private static int intOr(JsonObject obj, String key, int fallback) {
    JsonElement el = obj.get(key);
    if (el == null || !el.isJsonPrimitive()) {
      return fallback;
    }
    try {
      return el.getAsInt();
    } catch (NumberFormatException error) {
      return fallback;
    }
  }

  private static String requiredString(JsonObject obj, String key) {
    String value = stringOr(obj, key);
    if (value.isEmpty()) {
      throw new IllegalStateException("缺少字段：" + key);
    }
    return value;
  }

  private static String formOf(String... pairs) {
    StringBuilder builder = new StringBuilder();
    for (int i = 0; i < pairs.length; i += 2) {
      if (builder.length() > 0) {
        builder.append('&');
      }
      builder.append(encode(pairs[i])).append('=').append(encode(pairs[i + 1]));
    }
    return builder.toString();
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String stripTrailingSlash(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }

  int cachedUserCount() {
    return users.size();
  }

  @Override
  public void close() {
    users.clear();
    m2mToken = null;
  }
}
