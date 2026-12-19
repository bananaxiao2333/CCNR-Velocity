// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.proxy.ProxyServer;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;

/**
 * 维护联动与管制：决定是否因维护而对进服玩家做属性过滤，并阻止 Maintenance 插件抢先踢人。
 *
 * <p>设计意图（与 AccessPolicy 配合）：
 *
 * <ul>
 *   <li>平时：所有通过 Casdoor 认证的玩家都能进服，不做属性过滤；
 *   <li>维护期且管制开启：才按维护放行值过滤谁能进游戏服。
 * </ul>
 *
 * <p>准入判定权归 CCNR，Maintenance 插件只提供"是否维护中"的状态信号。为避免 Maintenance 在登录阶段把 所有玩家踢掉（那样玩家根本走不到 CCNR
 * 验证），联动开启时会在 {@code PreLoginEvent} 阶段通过它的 API 把 连接中的玩家临时加入白名单，验证/判定结束后移除。全程走 API、可读内存状态，不轮询任何本地文件。
 *
 * <p>维护状态来源（link=true）：反射调用 kennytv Maintenance 的公开 API {@code
 * MaintenanceProvider.get().isMaintenance()} ——直接读内存布尔值，零文件 IO、零网络开销。插件间类隔离，通过 Maintenance
 * 插件实例的类加载器加载 API 类。API 惰性解析，插件加载顺序不定，首次读取时若未就绪会重试。
 */
public final class MaintenanceGate {

  private static final Set<String> TRUTHY = Set.of("true", "1", "yes", "on", "maintenance");
  private static final String PROVIDER_CLASS = "eu.kennytv.maintenance.api.MaintenanceProvider";

  private final boolean link;
  private final boolean control;
  private final Path stateFile;
  private final String attribute;
  private final Set<String> allowedValues;
  private final ProxyServer proxy;
  private final Logger logger;
  private volatile Method isMaintenanceMethod;
  private volatile boolean apiUnavailableLogged;
  private volatile boolean whitelistWarnLogged;

  public MaintenanceGate(PluginConfig config, ProxyServer proxy, Logger logger) {
    this.link = config.maintenanceEnabled();
    this.control = config.maintenanceControl();
    this.stateFile =
        config.maintenanceStateFile().isEmpty() ? null : Path.of(config.maintenanceStateFile());
    this.attribute = config.accessAttribute();
    this.allowedValues = Set.copyOf(config.maintenanceGroups());
    this.proxy = proxy;
    this.logger = logger;
    if (link) {
      logger.info("维护联动已启用：通过 Maintenance API 读取维护状态（内存，无文件读取）");
    }
  }

  /** 是否启用"维护期属性管制"。平时返回 false，联动且维护中且管制开启才返回 true。 */
  public boolean enforcing() {
    return control && active();
  }

  /** 是否启用维护联动（决定是否需要临时加白名单绕过 Maintenance 抢先踢人）。 */
  public boolean linked() {
    return link;
  }

  /** 当前是否处于维护状态。无插件/未联动/读不到时一律按"非维护"处理，绝不误伤玩家。 */
  public boolean active() {
    if (link) {
      return activeViaApi();
    }
    return stateFile != null && readTruthyFile(stateFile);
  }

  /** 维护期判定：属性命中维护放行值才允许进游戏服。 */
  public boolean allows(CasdoorUser user) {
    return user.matches(attribute, allowedValues);
  }

  /**
   * 把连接中的玩家临时加入 Maintenance 白名单，避免它在登录阶段抢先踢人。
   *
   * <p>仅在联动开启且 API 可用时生效；失败静默降级（没有 Maintenance 插件时本就没有踢人行为）。
   *
   * @return 是否成功加入（调用方据此决定断开时是否需要移除）
   */
  public boolean whitelist(UUID uuid, String name) {
    if (!link || uuid == null) {
      return false;
    }
    Object settings = settings();
    if (settings == null) {
      return false;
    }
    try {
      Method add = settings.getClass().getMethod("addWhitelistedPlayer", UUID.class, String.class);
      boolean added = (boolean) add.invoke(settings, uuid, name == null ? "" : name);
      if (added) {
        logger.debug("已将 {} 临时加入 Maintenance 白名单，避免抢先踢人", name);
      }
      return added;
    } catch (ReflectiveOperationException | RuntimeException error) {
      logWhitelistWarnOnce(error);
      return false;
    }
  }

  /** 验证/判定结束后移除临时白名单，避免持久化残留。 */
  public void unwhitelist(UUID uuid) {
    if (!link || uuid == null) {
      return;
    }
    Object settings = settings();
    if (settings == null) {
      return;
    }
    try {
      Method remove = settings.getClass().getMethod("removeWhitelistedPlayer", UUID.class);
      remove.invoke(settings, uuid);
      logger.debug("已移除 {} 的临时 Maintenance 白名单", uuid);
    } catch (ReflectiveOperationException | RuntimeException error) {
      logWhitelistWarnOnce(error);
    }
  }

  /** 通过 Maintenance API 读内存状态；API 不可用时返回 false（非维护）。 */
  private boolean activeViaApi() {
    if (isMaintenanceMethod == null && !resolveApi()) {
      return false;
    }
    try {
      Class<?> provider = providerClass();
      if (provider == null) {
        return false;
      }
      Object maintenance = provider.getMethod("get").invoke(null);
      if (maintenance == null) {
        return false;
      }
      return (boolean) isMaintenanceMethod.invoke(maintenance);
    } catch (java.lang.reflect.InvocationTargetException error) {
      // 多因 Maintenance 插件尚未初始化完成（启动时序），静默降级并重置以便下次重新解析。
      isMaintenanceMethod = null;
      return false;
    } catch (ReflectiveOperationException | RuntimeException error) {
      logger.warn("读取 Maintenance API 状态失败，按非维护处理：{}", error.getClass().getSimpleName());
      return false;
    }
  }

  /** 拿到 Maintenance 的 Settings 对象（用于白名单操作），失败返回 null。 */
  private Object settings() {
    Class<?> provider = providerClass();
    if (provider == null) {
      return null;
    }
    try {
      Object maintenance = provider.getMethod("get").invoke(null);
      if (maintenance == null) {
        return null;
      }
      return maintenance.getClass().getMethod("getSettings").invoke(maintenance);
    } catch (ReflectiveOperationException | RuntimeException error) {
      logWhitelistWarnOnce(error);
      return null;
    }
  }

  /** 惰性解析 API：拿到 Maintenance 插件的类加载器后加载 Provider 与 isMaintenance 方法。 */
  private boolean resolveApi() {
    ClassLoader loader = maintenanceLoader();
    if (loader == null) {
      logUnavailableOnce();
      return false;
    }
    try {
      Class<?> provider = Class.forName(PROVIDER_CLASS, true, loader);
      Object maintenance = provider.getMethod("get").invoke(null);
      if (maintenance == null) {
        logUnavailableOnce();
        return false; // Maintenance 尚未初始化，下次再试
      }
      Method method = maintenance.getClass().getMethod("isMaintenance");
      method.setAccessible(true);
      this.isMaintenanceMethod = method;
      return true;
    } catch (ClassNotFoundException error) {
      logUnavailableOnce();
      return false;
    } catch (ReflectiveOperationException | RuntimeException error) {
      logger.warn("初始化 Maintenance API 失败，按非维护处理：{}", error.getClass().getSimpleName());
      return false;
    }
  }

  /** 已解析到 API 时缓存 Provider 类；否则每次通过插件加载器查。 */
  private Class<?> providerClass() {
    if (isMaintenanceMethod == null) {
      return null;
    }
    ClassLoader loader = maintenanceLoader();
    if (loader == null) {
      return null;
    }
    try {
      return Class.forName(PROVIDER_CLASS, true, loader);
    } catch (ClassNotFoundException error) {
      return null;
    }
  }

  /** 通过插件管理器拿到 Maintenance 实例的类加载器（插件间类隔离）。 */
  private ClassLoader maintenanceLoader() {
    try {
      Optional<PluginContainer> container = proxy.getPluginManager().getPlugin("maintenance");
      if (container.isEmpty() || container.get().getInstance().isEmpty()) {
        return null;
      }
      return container.get().getInstance().get().getClass().getClassLoader();
    } catch (RuntimeException error) {
      return null;
    }
  }

  private void logUnavailableOnce() {
    if (!apiUnavailableLogged) {
      apiUnavailableLogged = true;
      logger.warn("未找到 Maintenance API，按非维护处理（请确认 maintenance 插件已安装）");
    }
  }

  private void logWhitelistWarnOnce(Throwable error) {
    if (!whitelistWarnLogged) {
      whitelistWarnLogged = true;
      logger.warn(
          "调用 Maintenance 白名单 API 失败（{}）， Maintenance 可能抢先踢人：{}",
          error.getClass().getSimpleName(),
          error.getMessage());
    }
  }

  private boolean readTruthyFile(Path file) {
    try {
      if (!Files.isRegularFile(file)) {
        return false;
      }
      String content = Files.readString(file, StandardCharsets.UTF_8).trim();
      return TRUTHY.contains(content.toLowerCase(Locale.ROOT));
    } catch (IOException error) {
      logger.warn("读取维护状态文件失败，按非维护处理：{}", error.getMessage());
      return false;
    }
  }
}
