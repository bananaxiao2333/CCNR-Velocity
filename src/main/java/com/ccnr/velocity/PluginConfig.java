// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Casdoor 直连配置：properties 文件，缺项/越界一律启动失败，不静默钳制。 */
public record PluginConfig(
    String casdoorEndpoint,
    String clientId,
    String clientSecret,
    String organization,
    String accessAttribute,
    Set<String> accessAttributeValues,
    boolean requireEmailVerified,
    boolean rewriteUuid,
    boolean showCommandLogin,
    boolean maintenanceEnabled,
    boolean maintenanceControl,
    Set<String> maintenanceGroups,
    String maintenanceStateFile,
    boolean failOpen,
    int timeoutMillis,
    int authorizeTimeoutMillis,
    int userCacheTtlSeconds,
    String proxyId,
    String authServer,
    String lobbyServer,
    boolean skinEnabled,
    java.util.List<SkinResolver.SkinSource> skinSources,
    int skinTimeoutMillis,
    int skinCacheTtlSeconds,
    Messages messages) {

  private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]*");
  private static final Pattern ATTRIBUTE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.:-]*");
  // 属性值允许 owner/name 形式的组名（如 ccnr/ccnr_dev），因此额外允许斜杠。
  private static final Pattern ATTRIBUTE_VALUE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.:/-]*");

  public static PluginConfig load(Path file) throws IOException {
    Properties properties = new Properties();
    try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      properties.load(reader);
    }

    String endpoint = required(properties, "casdoor-endpoint");
    validateHttpUrl("casdoor-endpoint", endpoint);
    String clientId = required(properties, "client-id");
    String clientSecret = required(properties, "client-secret");
    String organization = identifier(properties, "organization", "ccnr");
    String accessAttribute = properties.getProperty("access-attribute", "groups").trim();
    if (!ATTRIBUTE.matcher(accessAttribute).matches()) {
      throw new IllegalArgumentException("access-attribute 含非法字符：" + accessAttribute);
    }
    Set<String> accessValues = groups(properties, "access-values", Set.of("ccnr/ccnr_dev"));
    boolean requireEmailVerified = bool(properties, "require-email-verified", true);
    boolean rewriteUuid = bool(properties, "rewrite-uuid", true);
    // 是否在登录提示里展示“命令登录”这条备用方式；默认关闭，只保留点击登录。
    boolean showCommandLogin = bool(properties, "login.show-command", false);
    // maintenance.enabled：是否联动维护插件；maintenance.control：维护期是否真的做属性管制。
    boolean maintenanceEnabled = bool(properties, "maintenance.enabled", false);
    boolean maintenanceControl = bool(properties, "maintenance.control", true);
    Set<String> maintenanceGroups = groups(properties, "maintenance.values", accessValues);
    String maintenanceStateFile = properties.getProperty("maintenance.state-file", "").trim();
    boolean failOpen = bool(properties, "fail-open", false);
    int timeout = integer(properties, "timeout-millis", 2000, 100, 30_000);
    int authorizeTimeout = integer(properties, "authorize-timeout-millis", 5000, 500, 30_000);
    int userCacheTtl = integer(properties, "user-cache-ttl-seconds", 60, 0, 3600);
    String proxyId = properties.getProperty("proxy-id", "velocity").trim();
    if (!IDENTIFIER.matcher(proxyId).matches()) {
      throw new IllegalArgumentException("proxy-id 只允许字母、数字与 _ . : -：" + proxyId);
    }
    String authServer = identifier(properties, "auth-server", "auth");
    String lobbyServer = identifier(properties, "lobby-server", "lobby");
    if (authServer.equals(lobbyServer)) {
      throw new IllegalArgumentException("auth-server 与 lobby-server 不能相同：" + authServer);
    }
    if (!maintenanceStateFile.isEmpty()) {
      Path resolved = Path.of(maintenanceStateFile);
      if (!resolved.isAbsolute()) {
        maintenanceStateFile = dataDirectoryOf(file) + "/" + maintenanceStateFile;
      }
    }

    boolean skinEnabled = bool(properties, "skin.enabled", true);
    java.util.List<SkinResolver.SkinSource> skinSources = skinSources(properties);
    int skinTimeout = integer(properties, "skin.timeout-millis", 1500, 100, 30_000);
    int skinCacheTtl = integer(properties, "skin.cache-ttl-seconds", 600, 0, 86400);

    return new PluginConfig(
        endpoint,
        clientId,
        clientSecret,
        organization,
        accessAttribute,
        accessValues,
        requireEmailVerified,
        rewriteUuid,
        showCommandLogin,
        maintenanceEnabled,
        maintenanceControl,
        maintenanceGroups,
        maintenanceStateFile,
        failOpen,
        timeout,
        authorizeTimeout,
        userCacheTtl,
        proxyId,
        authServer,
        lobbyServer,
        skinEnabled,
        skinSources,
        skinTimeout,
        skinCacheTtl,
        Messages.load(properties));
  }

  /**
   * 皮肤源列表：{@code skin.sources} 逗号分隔，按顺序尝试。
   *
   * <p>内置 mojang（正版）；其它名字按第三方 Yggdrasil 处理，读 {@code skin.<name>.api-root} / {@code
   * skin.<name>.profile-path}；offline 读 {@code skin.offline.value} / {@code
   * skin.offline.signature}（value 为空表示用默认皮肤）。
   */
  private static java.util.List<SkinResolver.SkinSource> skinSources(Properties properties) {
    String raw = properties.getProperty("skin.sources", "mojang").trim();
    if (raw.isEmpty()) {
      return java.util.List.of();
    }
    java.util.List<SkinResolver.SkinSource> result = new java.util.ArrayList<>();
    for (String token : raw.split(",")) {
      String id = token.trim();
      if (id.isEmpty()) {
        continue;
      }
      String prefix = "skin." + id + ".";
      switch (id) {
        case "mojang" -> {
          String apiRoot =
              properties.getProperty(prefix + "api-root", "https://api.mojang.com").trim();
          String sessionRoot =
              properties
                  .getProperty(prefix + "session-root", "https://sessionserver.mojang.com")
                  .trim();
          validateHttpUrl(prefix + "api-root", apiRoot);
          validateHttpUrl(prefix + "session-root", sessionRoot);
          result.add(
              new SkinResolver.SkinSource(
                  id,
                  SkinResolver.SkinSource.Kind.MOJANG,
                  stripTrailingSlash(apiRoot),
                  stripTrailingSlash(sessionRoot),
                  "",
                  "",
                  "",
                  ""));
        }
        case "offline" -> {
          String value = properties.getProperty(prefix + "value", "").trim();
          String signature = properties.getProperty(prefix + "signature", "").trim();
          result.add(
              new SkinResolver.SkinSource(
                  id, SkinResolver.SkinSource.Kind.OFFLINE, "", "", "", "", value, signature));
        }
        default -> {
          String apiRoot = properties.getProperty(prefix + "api-root", "").trim();
          if (apiRoot.isEmpty()) {
            throw new IllegalArgumentException("皮肤源 " + id + " 缺少 " + prefix + "api-root");
          }
          validateHttpUrl(prefix + "api-root", apiRoot);
          String profilePath = properties.getProperty(prefix + "profile-path", "").trim();
          String skinUrlPath = properties.getProperty(prefix + "skin-url-path", "").trim();
          result.add(
              new SkinResolver.SkinSource(
                  id,
                  SkinResolver.SkinSource.Kind.YGGDRASIL,
                  stripTrailingSlash(apiRoot),
                  "",
                  profilePath,
                  skinUrlPath,
                  "",
                  ""));
        }
      }
    }
    return java.util.List.copyOf(result);
  }

  private static String stripTrailingSlash(String value) {
    while (value.endsWith("/")) {
      value = value.substring(0, value.length() - 1);
    }
    return value;
  }

  private static String dataDirectoryOf(Path configFile) {
    Path parent = configFile.toAbsolutePath().getParent();
    return parent == null ? "." : parent.toString();
  }

  private static void validateHttpUrl(String key, String value) {
    URI uri;
    try {
      uri = URI.create(value);
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException(key + " 不是合法 URL：" + value, error);
    }
    if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) {
      throw new IllegalArgumentException(key + " 必须是 http(s) URL：" + value);
    }
    if (uri.getHost() == null || uri.getHost().isEmpty()) {
      throw new IllegalArgumentException(key + " 缺少主机名：" + value);
    }
  }

  /** 属性值列表：逗号分隔，保留原样（大小写敏感，token 值需精确匹配）。 */
  private static Set<String> groups(Properties properties, String key, Set<String> fallback) {
    String raw = properties.getProperty(key, "").trim();
    if (raw.isEmpty()) {
      return fallback;
    }
    Set<String> result =
        Arrays.stream(raw.split(","))
            .map(String::trim)
            .filter(value -> !value.isEmpty())
            .collect(Collectors.toCollection(LinkedHashSet::new));
    for (String value : result) {
      if (!ATTRIBUTE_VALUE.matcher(value).matches()) {
        throw new IllegalArgumentException(key + " 含非法属性值：" + value);
      }
    }
    if (result.isEmpty()) {
      throw new IllegalArgumentException(key + " 不能只由逗号组成");
    }
    return Set.copyOf(result);
  }

  private static String identifier(Properties properties, String key, String fallback) {
    String value = properties.getProperty(key, fallback).trim();
    if (!IDENTIFIER.matcher(value).matches()) {
      throw new IllegalArgumentException(key + " 只允许字母、数字与 _ . : -：" + value);
    }
    return value;
  }

  private static String required(Properties properties, String key) {
    String value = properties.getProperty(key, "").trim();
    if (value.isEmpty()) {
      throw new IllegalArgumentException("缺少必填配置：" + key);
    }
    return value;
  }

  private static boolean bool(Properties properties, String key, boolean fallback) {
    String raw = properties.getProperty(key, "").trim();
    if (raw.isEmpty()) {
      return fallback;
    }
    if ("true".equalsIgnoreCase(raw)) {
      return true;
    }
    if ("false".equalsIgnoreCase(raw)) {
      return false;
    }
    throw new IllegalArgumentException(key + " 必须是 true / false：" + raw);
  }

  private static int integer(Properties properties, String key, int fallback, int low, int high) {
    String raw = properties.getProperty(key, "").trim();
    int value = fallback;
    if (!raw.isEmpty()) {
      try {
        value = Integer.parseInt(raw);
      } catch (NumberFormatException error) {
        throw new IllegalArgumentException(key + " 不是整数：" + raw, error);
      }
    }
    if (value < low || value > high) {
      throw new IllegalArgumentException(key + " 必须在 " + low + "-" + high + " 之间：" + value);
    }
    return value;
  }
}
