// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.util.GameProfile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;

/**
 * 把玩家在游戏内的身份（UUID + 皮肤）一次性改写为 Casdoor 认证得到的身份。
 *
 * <p>Velocity 的 Player 没有公开的 setGameProfile API，只能在运行时找到持有 GameProfile 的字段， 用公开的 {@link
 * GameProfile#withId(UUID)} / {@link GameProfile#withProperties(List)} 构造新 profile 后替换。 多策略扫描
 * ConnectedPlayer 及其父类，兼容不同 Velocity 版本；失败时返回 false，由调用方按配置降级。
 */
public final class ProfileRewriter {

  /** 原始登录身份在 GameProfile 里的自定义属性名（便于插件/工具读取，避免改写后丢失）。 */
  public static final String ORIGINAL_UUID_PROPERTY = "ccnr_original_uuid";

  public static final String ORIGINAL_NAME_PROPERTY = "ccnr_original_name";

  private final boolean rewriteUuid;
  private final ProxyServer proxy;
  private final Logger logger;

  public ProfileRewriter(PluginConfig config, ProxyServer proxy, Logger logger) {
    this.rewriteUuid = config.rewriteUuid();
    this.proxy = proxy;
    this.logger = logger;
  }

  /**
   * 应用身份改写。
   *
   * @param player 目标玩家
   * @param casdoorUuid Casdoor 用户 UUID（可为空/非法，此时保留原 UUID）
   * @param skinProperty 皮肤属性（可为 null；为 null 时保留原属性）
   * @return 是否真正替换了 profile
   */
  public boolean apply(Player player, String casdoorUuid, GameProfile.Property skinProperty) {
    GameProfile current = player.getGameProfile();
    if (current == null) {
      logger.warn("玩家 {} 没有 GameProfile，跳过身份改写", player.getUsername());
      return false;
    }

    GameProfile replaced = current;
    boolean uuidWillChange = false;
    if (rewriteUuid) {
      UUID target = parseUuid(casdoorUuid);
      if (target != null && !target.equals(current.getId())) {
        // 撞车处理：目标 UUID 已被另一个在线玩家占用时，断开占位玩家，
        // 确保认证通过的玩家一定拿到正确的 Casdoor UUID —— 绝不让两人共用 UUID 导致数据串号。
        Optional<Player> occupant = proxy.getPlayer(target);
        if (occupant.isPresent() && !occupant.get().getUniqueId().equals(current.getId())) {
          Player other = occupant.get();
          logger.warn(
              "Casdoor UUID {} 与在线玩家 {} 撞车，断开占位玩家以保证 {} 使用正确 UUID",
              target,
              other.getUsername(),
              player.getUsername());
          other.disconnect(net.kyori.adventure.text.Component.text("账号在别处登录，连接已断开"));
        }
        replaced = replaced.withId(target);
        uuidWillChange = true;
      }
    }
    List<GameProfile.Property> properties = new ArrayList<>(replaced.getProperties());
    boolean changed = false;

    if (skinProperty != null) {
      properties.removeIf(property -> "textures".equals(property.getName()));
      properties.add(skinProperty);
      changed = true;
    }

    // 改写前把原始登录身份留一份进 profile，避免 UUID 被替换后原始信息彻底丢失。
    // 幂等：已有则不再写入，防止二次改写时把原始值覆盖成改写后的值。
    if (uuidWillChange && !hasProperty(properties, ORIGINAL_UUID_PROPERTY)) {
      properties.add(
          new GameProfile.Property(ORIGINAL_UUID_PROPERTY, current.getId().toString(), ""));
      changed = true;
    }
    if (uuidWillChange && !hasProperty(properties, ORIGINAL_NAME_PROPERTY)) {
      properties.add(new GameProfile.Property(ORIGINAL_NAME_PROPERTY, current.getName(), ""));
      changed = true;
    }

    if (changed) {
      replaced = replaced.withProperties(List.copyOf(properties));
    }
    if (replaced == current) {
      return true;
    }

    // UUID 变化时 Velocity 的内部注册表键（connectionsByUuid）会与 profile 不一致：
    // 玩家断开时按新 UUID 注销，删不掉旧键，残留导致下次同名玩家被判“already connected”。
    // 必须在换 profile 前按旧 UUID 注销、换完后按新 UUID 重新注册。
    //
    // 但 limbo 里的玩家此时还没有被 Velocity 注册：LimboAPI 要等离开 limbo、GameProfileRequestEvent
    // 走完后才调用 registerConnection。若在这里提前注册，离开 limbo 时 canRegisterConnection()
    // 会看到玩家自己，误判成 "You are already connected to this proxy!" 并断开。
    // 因此只有玩家本来就在注册表里（非 limbo 流程）时才迁移注册表键。
    boolean uuidChanged = uuidWillChange;
    boolean registered =
        uuidChanged && proxy.getPlayer(current.getId()).filter(p -> p == player).isPresent();
    if (registered && !syncRegistry(player, "unregisterConnection")) {
      logger.warn("注销玩家 {} 的旧连接注册失败，跳过身份改写以避免注册表不一致", player.getUsername());
      return false;
    }
    try {
      if (!setProfile(player, replaced)) {
        throw new IllegalStateException("未找到 GameProfile 字段");
      }
    } catch (ReflectiveOperationException | RuntimeException error) {
      logger.warn(
          "改写玩家 {} 的身份失败（{}），请检查 Velocity 版本兼容性",
          player.getUsername(),
          error.getClass().getSimpleName());
      if (registered) {
        syncRegistry(player, "registerConnection"); // 尝试恢复旧注册
      }
      return false;
    }
    if (registered && !syncRegistry(player, "registerConnection")) {
      // 注册表没恢复成功：回滚 profile，尽量让玩家维持原始身份，避免残留。
      logger.error("玩家 {} 新身份注册失败，回滚 profile", player.getUsername());
      try {
        setProfile(player, current);
      } catch (ReflectiveOperationException | RuntimeException ignored) {
        // 回滚失败只能记录，交由断开时的清理兜底。
      }
      if (registered) {
        syncRegistry(player, "registerConnection");
      }
      return false;
    }
    return true;
  }

  /** 反射调用 VelocityServer 的 register/unregisterConnection（内部 API，失败降级）。 */
  private boolean syncRegistry(Player player, String methodName) {
    try {
      Class<?> impl = proxy.getClass();
      Method target = null;
      for (Method method : impl.getMethods()) {
        if (method.getName().equals(methodName) && method.getParameterCount() == 1) {
          target = method;
          break;
        }
      }
      if (target == null) {
        logger.warn("Velocity 内部方法 {} 不存在，注册表未同步", methodName);
        return false;
      }
      target.setAccessible(true);
      target.invoke(proxy, player);
      return true;
    } catch (ReflectiveOperationException | RuntimeException error) {
      logger.warn("调用 Velocity {} 失败（{}）", methodName, error.getClass().getSimpleName());
      return false;
    }
  }

  public boolean enabled() {
    return rewriteUuid;
  }

  /** 玩家当前 profile 是否已留存原始登录身份（用于日志确认）。 */
  public boolean hasOriginalIdentity(Player player) {
    GameProfile profile = player.getGameProfile();
    if (profile == null) {
      return false;
    }
    return hasProperty(profile.getProperties(), ORIGINAL_UUID_PROPERTY);
  }

  private static boolean hasProperty(List<GameProfile.Property> properties, String name) {
    for (GameProfile.Property property : properties) {
      if (name.equals(property.getName())) {
        return true;
      }
    }
    return false;
  }

  private UUID parseUuid(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(value.trim());
    } catch (IllegalArgumentException error) {
      logger.warn("Casdoor 用户 UUID 非法，跳过 UUID 改写：{}", value);
      return null;
    }
  }

  private boolean setProfile(Player player, GameProfile profile)
      throws ReflectiveOperationException {
    List<Field> fields = new ArrayList<>();
    for (Class<?> type = player.getClass(); type != null; type = type.getSuperclass()) {
      for (Field field : type.getDeclaredFields()) {
        if (field.getType() == GameProfile.class) {
          fields.add(field);
        }
      }
    }
    if (fields.isEmpty()) {
      return false;
    }
    boolean changed = false;
    for (Field field : fields) {
      field.setAccessible(true);
      field.set(player, profile);
      changed = true;
    }
    return changed;
  }
}
