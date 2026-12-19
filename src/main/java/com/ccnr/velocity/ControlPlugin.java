// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;

/**
 * Casdoor 设备码登录 + UUID 投影的编排入口。
 *
 * <p>玩家连上代理、进入任何后端服之前，由 {@link PassLimbo} 送入 LimboAPI 虚拟世界；在那里玩家能看见可点击的 CCNR Pass
 * 设备码提示，授权通过后本插件做准入判定、改写 UUID/皮肤，再让玩家离开虚拟世界进入游戏服。
 *
 * <p>维护判定权归 CCNR：联动开启时在 {@link PreLoginEvent} 阶段把连接中的玩家临时加入 Maintenance 白名单，
 * 避免它按自己的规则抢先踢人；验证完成后由本插件按维护放行值决定是否放行。
 */
@Plugin(
    id = "ccnr-control",
    name = "CCNR Control",
    version = "0.3.0",
    description = "CCNR Casdoor 直连准入",
    authors = {"CCNR"})
public final class ControlPlugin {

  private final ProxyServer server;
  private final Logger logger;
  private final Path dataDirectory;

  /** 每个玩家为绕过 Maintenance 抢先踢人而加过的所有 UUID（改写前后都要清理）。 */
  private final Map<String, Set<UUID>> whitelistedUuids = new ConcurrentHashMap<>();

  private PluginConfig config;
  private CasdoorClient casdoor;
  private AccessPolicy policy;
  private MaintenanceGate maintenance;
  private ProfileRewriter profileRewriter;
  private SkinResolver skinResolver;
  private EmbeddedLimbo embeddedLimbo;
  private PassLimbo passLimbo;

  @Inject
  public ControlPlugin(ProxyServer server, Logger logger, @DataDirectory Path dataDirectory) {
    this.server = server;
    this.logger = logger;
    this.dataDirectory = dataDirectory;
  }

  @Subscribe
  public void onProxyInitialize(ProxyInitializeEvent event) {
    try {
      config = loadConfig();
      casdoor = new CasdoorClient(config);
      policy = new AccessPolicy(config);
      maintenance = new MaintenanceGate(config, server, logger);
      profileRewriter = new ProfileRewriter(config, server, logger);
      skinResolver = new SkinResolver(config, logger);
      embeddedLimbo = EmbeddedLimbo.start(this, server, logger, dataDirectory);
      passLimbo =
          new PassLimbo(this, server, logger, config, new Admission(), embeddedLimbo.factory());
      server.getEventManager().register(this, passLimbo);
      logger.info(
          "CCNR Casdoor 直连已启用：{}（组织={}，属性={}，放行值={}，UUID改写={}，皮肤={}，命令提示={}，虚拟等待室=true，维护联动={}，管制={}，维护中={}）",
          config.casdoorEndpoint(),
          config.organization(),
          config.accessAttribute(),
          config.accessAttributeValues(),
          config.rewriteUuid(),
          skinResolver.enabled(),
          config.showCommandLogin(),
          config.maintenanceEnabled(),
          config.maintenanceControl(),
          maintenance.active());
    } catch (IOException | IllegalArgumentException | IllegalStateException error) {
      logger.error("CCNR 初始化失败，插件停用：{}", error.getMessage(), error);
      shutdown();
    }
  }

  /**
   * 维护联动时，在登录最早期把玩家加入 Maintenance 白名单，避免它在登录阶段抢先踢人。
   *
   * <p>准入判定权因此完全归 CCNR。没装 Maintenance 插件或联动关闭时是空操作。
   */
  @Subscribe
  public void onPreLogin(PreLoginEvent event) {
    if (config == null || maintenance == null || !maintenance.linked()) {
      return;
    }
    UUID uuid = event.getUniqueId();
    if (uuid == null) {
      return;
    }
    if (maintenance.whitelist(uuid, event.getUsername())) {
      whitelistedUuids
          .computeIfAbsent(key(event.getUsername()), ignored -> ConcurrentHashMap.newKeySet())
          .add(uuid);
    }
  }

  @Subscribe
  public void onDisconnect(DisconnectEvent event) {
    releaseWhitelist(key(event.getPlayer().getUsername()));
  }

  /** 把 Casdoor 验证、准入判定、身份改写接到 PassLimbo 的会话流程上。 */
  private final class Admission implements PassLimbo.Admission {
    @Override
    public DeviceLoginInfo begin(Player player) {
      try {
        return casdoor.beginDeviceLogin();
      } catch (CasdoorException error) {
        logger.warn("无法发起 Casdoor 登录：{}", error.getMessage());
        return null;
      }
    }

    @Override
    public DeviceLoginState poll(DeviceLoginInfo info) {
      try {
        return casdoor.deviceLoginStatus(info);
      } catch (CasdoorException error) {
        logger.warn("查询 Casdoor 登录状态失败：{}", error.getMessage());
        return null;
      }
    }

    @Override
    public String decideAndApply(Player player, DeviceLoginState state) {
      CasdoorUser user = state.user();

      // 基础检查（禁用/邮箱）始终做；属性管制只在"维护联动 + 管制开启 + 维护中"时进行。
      // 平时：所有通过 Casdoor 认证的玩家都能进服，不按 groups 过滤。
      AccessPolicy.Result decision = policy.evaluate(user, false);
      if (!decision.allowed()) {
        logger.info("{} 通过 Casdoor 登录但被拒：{}", player.getUsername(), decision.reason());
        return decision.message().isBlank()
            ? config.messages().text(Messages.ERROR_ACCESS_DENIED)
            : decision.message();
      }
      if (maintenance.enforcing() && !maintenance.allows(user)) {
        logger.info("{} 维护管制期间不在放行名单，断开", player.getUsername());
        return config.messages().text(Messages.ERROR_MAINTENANCE);
      }

      // 皮肤解析失败不影响登录；拿不到就保持默认皮肤。
      var skin = skinResolver.resolve(player.getUsername());
      UUID originalUuid = player.getUniqueId();
      boolean rewritten = profileRewriter.apply(player, user.uuid(), skin.orElse(null));

      // UUID 改写后把新 UUID 一并临时放行，避免 Maintenance 按新 UUID 检查时误踢。
      if (maintenance.linked() && rewritten) {
        UUID newUuid = player.getUniqueId();
        if (!newUuid.equals(originalUuid) && maintenance.whitelist(newUuid, player.getUsername())) {
          whitelistedUuids
              .computeIfAbsent(key(player.getUsername()), ignored -> ConcurrentHashMap.newKeySet())
              .add(newUuid);
        }
      }

      logger.info(
          "CCNR Pass 验证通过：{}（{}，UUID改写={}，皮肤={}，原始身份留档={}）",
          player.getUsername(),
          user.userId(),
          rewritten,
          skin.isPresent(),
          profileRewriter.hasOriginalIdentity(player));
      return null;
    }
  }

  private void releaseWhitelist(String key) {
    Set<UUID> uuids = whitelistedUuids.remove(key);
    if (uuids == null || uuids.isEmpty() || maintenance == null) {
      return;
    }
    for (UUID uuid : uuids) {
      maintenance.unwhitelist(uuid);
    }
  }

  @Subscribe
  public void onProxyShutdown(ProxyShutdownEvent event) {
    shutdown();
  }

  private PluginConfig loadConfig() throws IOException {
    Files.createDirectories(dataDirectory);
    Path configFile = dataDirectory.resolve("config.properties");
    if (Files.notExists(configFile)) {
      try (InputStream defaults = getClass().getResourceAsStream("/config.properties")) {
        if (defaults == null) {
          throw new IOException("缺少内置 config.properties");
        }
        Files.copy(defaults, configFile);
      }
    }
    return PluginConfig.load(configFile);
  }

  private static String key(String username) {
    return username.toLowerCase(Locale.ROOT);
  }

  private void shutdown() {
    if (passLimbo != null) {
      passLimbo.shutdown();
      passLimbo = null;
    }
    if (embeddedLimbo != null) {
      embeddedLimbo.shutdown();
      embeddedLimbo = null;
    }
    whitelistedUuids.keySet().forEach(this::releaseWhitelist);
    whitelistedUuids.clear();
    if (casdoor != null) {
      casdoor.close();
      casdoor = null;
    }
    policy = null;
    maintenance = null;
    profileRewriter = null;
    if (skinResolver != null) {
      skinResolver.close();
      skinResolver = null;
    }
  }
}
