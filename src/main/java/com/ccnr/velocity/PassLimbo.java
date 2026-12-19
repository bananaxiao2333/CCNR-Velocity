// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.elytrium.limboapi.api.Limbo;
import net.elytrium.limboapi.api.LimboFactory;
import net.elytrium.limboapi.api.LimboSessionHandler;
import net.elytrium.limboapi.api.chunk.Dimension;
import net.elytrium.limboapi.api.chunk.VirtualWorld;
import net.elytrium.limboapi.api.event.LoginLimboRegisterEvent;
import net.elytrium.limboapi.api.player.GameMode;
import net.elytrium.limboapi.api.player.LimboPlayer;
import org.slf4j.Logger;

/**
 * 用 LimboAPI 在代理进程内生成虚拟世界作为 CCNR Pass 等待室。
 *
 * <p>玩家连上代理、尚未进入任何后端服时，被送进这个虚拟世界。这里客户端处于完整的 play 状态，能看到可点击的 设备码提示、actionbar、bossbar；验证通过后由 {@link
 * LimboPlayer#disconnect()} 让玩家离开 limbo、继续正常登录流程 进入游戏服。相比外部 NanoLimbo，少了独立进程与端口，且体验无缝。
 *
 * <p>准入判定、UUID 改写、皮肤、维护联动等业务逻辑通过 {@link Admission} 回调注入，本类只负责虚拟世界的呈现与会话生命周期。
 */
public final class PassLimbo {

  /**
   * 准入回调：由 ControlPlugin 实现，负责 Casdoor 验证、判定、身份改写。
   *
   * <p>返回结果决定去向：allowed=true 放行并离开 limbo；否则断开并给出原因。
   */
  public interface Admission {
    /** 发起设备码登录，返回给玩家展示的信息；失败返回 null 由调用方断开。 */
    DeviceLoginInfo begin(Player player);

    /** 轮询一次登录状态；异常返回 null（保持等待）。 */
    DeviceLoginState poll(DeviceLoginInfo info);

    /** 判定并落地身份（禁用/邮箱/维护管制、UUID 改写、皮肤）。返回 null 表示放行，非空为拒绝原因。 */
    String decideAndApply(Player player, DeviceLoginState state);
  }

  private final Object pluginOwner;
  private final ProxyServer server;
  private final Logger logger;
  private final PluginConfig config;
  private final Admission admission;
  private final LimboFactory factory;
  private final Limbo limbo;

  /** key = 玩家名小写；只跟踪"仍在 limbo 等待验证"的会话。 */
  private final Map<String, PendingLogin> pending = new ConcurrentHashMap<>();

  public PassLimbo(
      Object pluginOwner,
      ProxyServer server,
      Logger logger,
      PluginConfig config,
      Admission admission,
      LimboFactory factory) {
    this.pluginOwner = pluginOwner;
    this.server = server;
    this.logger = logger;
    this.config = config;
    this.admission = admission;
    this.factory = factory;
    this.limbo = createLimbo(factory);
    logger.info("CCNR Pass 虚拟等待室已就绪（LimboAPI {}）", factory.getPrepareMaxVersion());
  }

  private Limbo createLimbo(LimboFactory factory) {
    VirtualWorld world = factory.createVirtualWorld(Dimension.THE_END, 0, 64, 0, 0, 0);
    return factory
        .createLimbo(world)
        .setName("CCNR Pass")
        .setGameMode(GameMode.SPECTATOR)
        .setReducedDebugInfo(true)
        .setShouldRejoin(false)
        .setViewDistance(2);
  }

  /** 登录阶段把需要验证的玩家送进 limbo。 */
  @Subscribe
  public void onLoginLimboRegister(LoginLimboRegisterEvent event) {
    Player player = event.getPlayer();
    event.addOnJoinCallback(() -> limbo.spawnPlayer(player, new PassSession(player)));
  }

  @Subscribe
  public void onDisconnect(DisconnectEvent event) {
    pending.remove(key(event.getPlayer().getUsername()));
  }

  /** 玩家进入虚拟世界后才发提示、启动轮询——此时客户端能正常渲染聊天与可点击链接。 */
  private final class PassSession implements LimboSessionHandler {
    private final Player proxyPlayer;
    private volatile LimboPlayer limboPlayer;
    private volatile PendingLogin state;

    private PassSession(Player proxyPlayer) {
      this.proxyPlayer = proxyPlayer;
    }

    @Override
    public void onSpawn(Limbo limbo, LimboPlayer player) {
      this.limboPlayer = player;
      player.disableFalling();
      String key = key(proxyPlayer.getUsername());
      if (pending.containsKey(key)) {
        return;
      }
      DeviceLoginInfo info = admission.begin(proxyPlayer);
      if (info == null) {
        proxyPlayer.disconnect(
            net.kyori.adventure.text.Component.text(
                config.messages().text(Messages.ERROR_PASS_UNAVAILABLE)));
        return;
      }
      PendingLogin login = new PendingLogin(info);
      state = login;
      pending.put(key, login);
      sendLoginPrompt(proxyPlayer, info);
      login.actionBar =
          server
              .getScheduler()
              .buildTask(pluginOwner, () -> sendActionBar(proxyPlayer, info))
              .repeat(Duration.ofSeconds(2))
              .schedule();
      login.task =
          server
              .getScheduler()
              .buildTask(pluginOwner, () -> poll(proxyPlayer, key, login, player))
              .repeat(Duration.ofSeconds(Math.max(1, info.interval())))
              .schedule();
      logger.info(
          "等待 {} 在虚拟等待室完成 Casdoor 登录（{}，{} 秒内有效）",
          proxyPlayer.getUsername(),
          info.userCode(),
          info.expiresIn());
    }

    @Override
    public void onDisconnect() {
      PendingLogin login = state;
      if (login != null) {
        if (login.task != null) {
          login.task.cancel();
        }
        if (login.actionBar != null) {
          login.actionBar.cancel();
        }
        pending.remove(key(proxyPlayer.getUsername()), login);
      }
    }
  }

  private void poll(Player player, String key, PendingLogin login, LimboPlayer limboPlayer) {
    if (!player.isActive() || pending.get(key) != login) {
      cancel(login);
      return;
    }
    DeviceLoginState status = admission.poll(login.info);
    if (status == null) {
      return;
    }
    switch (status.state()) {
      case PENDING, UNKNOWN -> {
        return;
      }
      case APPROVED -> {
        String denial = admission.decideAndApply(player, status);
        pending.remove(key, login);
        cancel(login);
        if (denial != null) {
          player.disconnect(net.kyori.adventure.text.Component.text(denial));
          return;
        }
        player.sendMessage(
            net.kyori.adventure.text.Component.text(
                config.messages().text(Messages.LOGIN_SUCCESS),
                net.kyori.adventure.text.format.NamedTextColor.GREEN,
                net.kyori.adventure.text.format.TextDecoration.BOLD));
        // 离开 limbo，继续正常登录流程进入 lobby（try=["lobby"]）。
        limboPlayer.disconnect();
      }
      case DENIED, EXPIRED -> {
        pending.remove(key, login);
        cancel(login);
        String message =
            status.message().isBlank()
                ? config.messages().text(Messages.ERROR_LOGIN_FAILED)
                : status.message();
        logger.info("{} Casdoor 登录未通过：{}", player.getUsername(), message);
        player.disconnect(net.kyori.adventure.text.Component.text(message));
      }
    }
  }

  private void sendLoginPrompt(Player player, DeviceLoginInfo info) {
    Messages messages = config.messages();
    String code = info.userCode();
    String minutes = String.valueOf(Math.max(1, info.expiresIn() / 60));
    net.kyori.adventure.text.Component title =
        net.kyori.adventure.text.Component.text(
            messages.text(Messages.LOGIN_TITLE),
            net.kyori.adventure.text.format.NamedTextColor.GOLD);
    player.sendMessage(title);
    player.sendMessage(
        net.kyori.adventure.text.Component.text(
            messages.text(Messages.LOGIN_HEADING),
            net.kyori.adventure.text.format.NamedTextColor.YELLOW,
            net.kyori.adventure.text.format.TextDecoration.BOLD));
    player.sendMessage(
        net.kyori.adventure.text.Component.text(
                messages.text(Messages.LOGIN_BUTTON),
                net.kyori.adventure.text.format.NamedTextColor.GREEN,
                net.kyori.adventure.text.format.TextDecoration.BOLD,
                net.kyori.adventure.text.format.TextDecoration.UNDERLINED)
            .clickEvent(net.kyori.adventure.text.event.ClickEvent.openUrl(info.verificationUri()))
            .hoverEvent(
                net.kyori.adventure.text.event.HoverEvent.showText(
                    net.kyori.adventure.text.Component.text(
                        info.verificationUri(),
                        net.kyori.adventure.text.format.NamedTextColor.GRAY))));
    if (config.showCommandLogin()) {
      player.sendMessage(
          net.kyori.adventure.text.Component.text(
              messages.text(Messages.LOGIN_OR_COMMAND),
              net.kyori.adventure.text.format.NamedTextColor.GRAY));
      player.sendMessage(
          net.kyori.adventure.text.Component.text(
                  messages.format(Messages.LOGIN_COMMAND, Map.of("code", code)),
                  net.kyori.adventure.text.format.NamedTextColor.AQUA,
                  net.kyori.adventure.text.format.TextDecoration.BOLD)
              .clickEvent(net.kyori.adventure.text.event.ClickEvent.copyToClipboard("/登录 " + code))
              .hoverEvent(
                  net.kyori.adventure.text.event.HoverEvent.showText(
                      net.kyori.adventure.text.Component.text(
                          messages.text(Messages.LOGIN_HOVER_COMMAND),
                          net.kyori.adventure.text.format.NamedTextColor.GRAY))));
    }
    player.sendMessage(
        net.kyori.adventure.text.Component.text(
            messages.format(Messages.LOGIN_FOOTER, Map.of("minutes", minutes)),
            net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY));
  }

  private void sendActionBar(Player player, DeviceLoginInfo info) {
    if (!player.isActive()) {
      return;
    }
    Messages messages = config.messages();
    player.sendActionBar(
        net.kyori.adventure.text.Component.text()
            .append(
                net.kyori.adventure.text.Component.text(
                        messages.text(Messages.LOGIN_ACTIONBAR),
                        net.kyori.adventure.text.format.NamedTextColor.YELLOW,
                        net.kyori.adventure.text.format.TextDecoration.UNDERLINED)
                    .clickEvent(
                        net.kyori.adventure.text.event.ClickEvent.openUrl(info.verificationUri())))
            .append(
                config.showCommandLogin()
                    ? net.kyori.adventure.text.Component.empty()
                        .append(
                            net.kyori.adventure.text.Component.text(
                                " ", net.kyori.adventure.text.format.NamedTextColor.GRAY))
                        .append(
                            net.kyori.adventure.text.Component.text(
                                    messages.format(
                                        Messages.LOGIN_ACTIONBAR_HINT,
                                        Map.of("code", info.userCode())),
                                    net.kyori.adventure.text.format.NamedTextColor.GRAY)
                                .clickEvent(
                                    net.kyori.adventure.text.event.ClickEvent.copyToClipboard(
                                        "/登录 " + info.userCode())))
                    : net.kyori.adventure.text.Component.empty())
            .build());
  }

  public void shutdown() {
    for (PendingLogin login : pending.values()) {
      cancel(login);
    }
    pending.clear();
    limbo.dispose();
  }

  private static void cancel(PendingLogin login) {
    if (login.task != null) {
      login.task.cancel();
    }
    if (login.actionBar != null) {
      login.actionBar.cancel();
    }
  }

  private static String key(String username) {
    return username.toLowerCase(Locale.ROOT);
  }

  private static final class PendingLogin {
    private final DeviceLoginInfo info;
    private volatile ScheduledTask task;
    private volatile ScheduledTask actionBar;

    private PendingLogin(DeviceLoginInfo info) {
      this.info = info;
    }
  }
}
