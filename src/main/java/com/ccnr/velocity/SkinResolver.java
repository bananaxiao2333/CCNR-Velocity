// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.velocitypowered.api.util.GameProfile;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;

/**
 * 多源皮肤解析器：按配置顺序尝试从正版/第三方 Yggdrasil 站/离线默认，按玩家名取皮肤纹理。
 *
 * <p>认证权威始终是 Casdoor；本类只负责“皮肤从哪来”，不改变登录判定。所有 HTTP 都带 deadline，结果带 TTL 缓存；
 * 任何源失败都只降级到下一个源，绝不影响登录放行，也不在日志里打印纹理或令牌。
 */
public final class SkinResolver implements AutoCloseable {

  private final boolean enabled;
  private final List<SkinSource> sources;
  private final Duration timeout;
  private final Duration cacheTtl;
  private final HttpClient http;
  private final Logger logger;
  private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

  public SkinResolver(PluginConfig config, Logger logger) {
    this.enabled = config.skinEnabled();
    this.sources = config.skinSources();
    this.timeout = Duration.ofMillis(config.skinTimeoutMillis());
    this.cacheTtl = Duration.ofSeconds(config.skinCacheTtlSeconds());
    this.logger = logger;
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
  }

  public boolean enabled() {
    return enabled;
  }

  /** 按玩家名解析皮肤纹理属性。返回 empty 表示所有源都没有可用皮肤（保持原样/默认皮肤）。 */
  public Optional<GameProfile.Property> resolve(String playerName) {
    if (!enabled || playerName == null || playerName.isBlank() || sources.isEmpty()) {
      return Optional.empty();
    }
    String key = playerName.toLowerCase(Locale.ROOT);
    CacheEntry cached = cache.get(key);
    if (cached != null && Instant.now().isBefore(cached.expiry())) {
      return cached.value();
    }

    Optional<GameProfile.Property> result = Optional.empty();
    for (SkinSource source : sources) {
      try {
        result = resolveFrom(source, playerName);
        if (result.isPresent()) {
          logger.info("皮肤解析成功：{} 命中源 {}（{}）", playerName, source.id(), source.kind().name());
          break;
        }
      } catch (Exception error) {
        logger.warn("皮肤源 {} 解析失败（{}），尝试下一个源", source.id(), error.getClass().getSimpleName());
      }
    }

    // miss 也缓存一小段时间，避免每次登录都把全部源打一遍。
    cache.put(key, new CacheEntry(result, Instant.now().plus(cacheTtl)));
    return result;
  }

  private Optional<GameProfile.Property> resolveFrom(SkinSource source, String playerName)
      throws IOException, InterruptedException {
    return switch (source.kind()) {
      case MOJANG -> fromMojang(source, playerName);
      case YGGDRASIL -> fromYggdrasil(source, playerName);
      case OFFLINE -> fromOffline(source);
    };
  }

  /** 正版 Mojang：用户名 -> UUID -> profile（properties 里含 textures value/signature）。 */
  private Optional<GameProfile.Property> fromMojang(SkinSource source, String playerName)
      throws IOException, InterruptedException {
    String nameUrl = source.apiRoot() + "/users/profiles/minecraft/" + encode(playerName);
    String body = getJson(nameUrl);
    if (body == null) {
      return Optional.empty();
    }
    JsonObject nameObj = JsonParser.parseString(body).getAsJsonObject();
    String uuid = stringOr(nameObj, "id");
    if (uuid.isEmpty()) {
      return Optional.empty();
    }
    String profileUrl = source.sessionRoot() + "/session/minecraft/profile/" + uuid;
    String profileBody = getJson(profileUrl);
    if (profileBody == null) {
      return Optional.empty();
    }
    return toProperty(texturesFromProfile(JsonParser.parseString(profileBody).getAsJsonObject()));
  }

  /**
   * 第三方站（Blessing Skin 系）皮肤获取，两条路按可用性回退：
   *
   * <ol>
   *   <li>profile-path：按用户名查 UUID 再查 profile，取带签名的 textures（部分站点支持）；
   *   <li>skin-url-path：按用户名直接请求皮肤图片（如 {@code /skin/{name}.png}），返回图片则构造无签名纹理。
   * </ol>
   */
  private Optional<GameProfile.Property> fromYggdrasil(SkinSource source, String playerName)
      throws IOException, InterruptedException {
    String uuid = "";
    // 路径 1：带签名的 profile。
    if (!source.profilePath().isBlank()) {
      String nameUrl = source.apiRoot() + "/api/users/profiles/minecraft/" + encode(playerName);
      String body = getJson(nameUrl);
      if (body != null) {
        uuid = stringOr(JsonParser.parseString(body).getAsJsonObject(), "id");
      }
      if (!uuid.isEmpty()) {
        String profileUrl = source.apiRoot() + source.profilePath().replace("{uuid}", uuid);
        String profileBody = getJson(profileUrl);
        if (profileBody != null) {
          Optional<GameProfile.Property> signed =
              toProperty(
                  texturesFromProfile(JsonParser.parseString(profileBody).getAsJsonObject()));
          if (signed.isPresent()) {
            return signed;
          }
        }
      }
    }

    // 路径 2：无签名的皮肤图片 URL。
    if (!source.skinUrlPath().isBlank()) {
      String skinUrl =
          source.apiRoot()
              + source.skinUrlPath().replace("{name}", encode(playerName)).replace("{uuid}", uuid);
      if (isImage(skinUrl)) {
        return Optional.of(new GameProfile.Property("textures", encodeTexturesValue(skinUrl), ""));
      }
    }
    return Optional.empty();
  }

  /** 请求 URL，仅当返回 200 且 Content-Type 为 image/* 时视为有效皮肤。 */
  private boolean isImage(String url) throws IOException, InterruptedException {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Accept", "image/png")
            .GET()
            .build();
    HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
    if (response.statusCode() != 200) {
      return false;
    }
    String contentType =
        response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
    return contentType.startsWith("image/");
  }

  private static Optional<GameProfile.Property> toProperty(Optional<Textures> textures) {
    return textures.map(
        value -> new GameProfile.Property("textures", value.value(), value.signature()));
  }

  /** 离线默认：用一个固定皮肤拥有者的 textures（其 value/signature 需可公开取到）。 */
  private Optional<GameProfile.Property> fromOffline(SkinSource source)
      throws IOException, InterruptedException {
    if (source.offlineValue().isBlank()) {
      return Optional.empty(); // 留空 = 使用默认 Steve/Alex，不写 textures
    }
    String signature = source.offlineSignature();
    return Optional.of(new GameProfile.Property("textures", source.offlineValue(), signature));
  }

  /** 从 skin URLs 构造标准 textures 的 value（base64 JSON）。包级可见以便单测。 */
  static String encodeTexturesValue(String skinUrl) {
    String json = "{\"textures\":{\"SKIN\":{\"url\":\"" + skinUrl + "\"}}}";
    return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }

  /** 从 profile JSON 的 properties 里取出 textures（value + signature）。包级可见以便单测。 */
  static Optional<Textures> texturesFromProfile(JsonObject obj) {
    JsonElement propsEl = obj.get("properties");
    if (propsEl == null || !propsEl.isJsonArray()) {
      return Optional.empty();
    }
    JsonArray props = propsEl.getAsJsonArray();
    for (JsonElement el : props) {
      if (!el.isJsonObject()) {
        continue;
      }
      JsonObject prop = el.getAsJsonObject();
      if (!"textures".equals(stringOr(prop, "name"))) {
        continue;
      }
      String value = stringOr(prop, "value");
      if (value.isEmpty()) {
        return Optional.empty();
      }
      String signature = stringOr(prop, "signature");
      return Optional.of(new Textures(value, signature));
    }
    return Optional.empty();
  }

  /** 返回响应体；404/204 等“没有此用户”视为 null，不抛异常。 */
  private String getJson(String url) throws IOException, InterruptedException {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Accept", "application/json")
            .GET()
            .build();
    HttpResponse<String> response =
        http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      return null;
    }
    String body = response.body();
    if (body == null || body.isBlank()) {
      return null;
    }
    // 防御：确保是 JSON 对象而不是 HTML 错误页。
    try {
      JsonParser.parseString(body).getAsJsonObject();
    } catch (RuntimeException error) {
      return null;
    }
    return body;
  }

  private static String stringOr(JsonObject obj, String key) {
    JsonElement el = obj.get(key);
    if (el == null || !el.isJsonPrimitive()) {
      return "";
    }
    return el.getAsString().trim();
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  @Override
  public void close() {
    cache.clear();
  }

  private record CacheEntry(Optional<GameProfile.Property> value, Instant expiry) {}

  /** 纹理数据与签名（不依赖 Velocity 类型，便于纯逻辑测试）。 */
  record Textures(String value, String signature) {}

  /** 一个皮肤源的配置投影。 */
  public record SkinSource(
      String id,
      Kind kind,
      String apiRoot,
      String sessionRoot,
      String profilePath,
      String skinUrlPath,
      String offlineValue,
      String offlineSignature) {

    public enum Kind {
      MOJANG,
      YGGDRASIL,
      OFFLINE
    }
  }
}
