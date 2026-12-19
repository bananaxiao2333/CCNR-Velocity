// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.plugin.PluginDescription;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import net.elytrium.limboapi.api.LimboFactory;
import org.slf4j.Logger;

/**
 * 把 LimboAPI 的插件实现内嵌进本插件 jar。
 *
 * <p>LimboAPI 是以 Velocity 插件形式发布的，正常用法是单独部署到 plugins/。为了让 CCNR Control 一个 jar 就能运行， 构建时把
 * limboapi-1.2.0.jar 的类与资源 shade 进本插件，这里按 LimboAPI 自己的插件生命周期手工构造、初始化并保持监听。
 *
 * <p>LimboAPI 的实现类由 Java 25 编译，而本插件保持 Java 17 目标与 Java 21 构建环境，因此只能通过反射访问实现类； 对外的 {@link
 * LimboFactory} 接口仍由编译期依赖直接引用。
 */
final class EmbeddedLimbo {

  private static final String LIMBO_CLASS = "net.elytrium.limboapi.LimboAPI";
  private static final String METRICS_FACTORY_CLASS =
      "net.elytrium.limboapi.thirdparty.org.bstats.velocity.Metrics$Factory";

  /** VelocityPluginManager 里"插件实例 → PluginContainer"的映射字段。 */
  private static final String PLUGIN_INSTANCES_FIELD = "pluginInstances";

  private final ProxyServer server;
  private final Logger logger;
  private final Object limboApi;
  private final LimboFactory factory;
  private ScheduledTask postInitializeTask;

  private EmbeddedLimbo(ProxyServer server, Logger logger, Object limboApi, LimboFactory factory) {
    this.server = server;
    this.logger = logger;
    this.limboApi = limboApi;
    this.factory = factory;
  }

  static EmbeddedLimbo start(Object owner, ProxyServer server, Logger logger, Path dataDirectory) {
    try {
      ClassLoader loader = EmbeddedLimbo.class.getClassLoader();
      Object metricsFactory = createMetricsFactory(loader, server, logger, dataDirectory);
      Class<?> limboClass = Class.forName(LIMBO_CLASS, true, loader);
      Constructor<?> constructor =
          limboClass.getConstructor(
              Logger.class, ProxyServer.class, metricsFactory.getClass(), Path.class);
      Object limboApi =
          constructor.newInstance(
              logger, server, metricsFactory, dataDirectory.resolve("limboapi"));
      registerContainer(server, limboApi);
      EmbeddedLimbo embedded = new EmbeddedLimbo(server, logger, limboApi, (LimboFactory) limboApi);
      embedded.initialize(owner);
      return embedded;
    } catch (ReflectiveOperationException | LinkageError error) {
      Throwable cause = rootCause(error);
      throw new IllegalStateException("内置 LimboAPI 初始化失败：" + cause.getMessage(), cause);
    }
  }

  LimboFactory factory() {
    return factory;
  }

  private void initialize(Object owner) throws ReflectiveOperationException {
    try {
      invoke("onProxyInitialization", new ProxyInitializeEvent());
    } catch (IllegalStateException error) {
      // LimboAPI 初始化末尾会去 GitHub 检查更新；网络不通时抛异常，但此前的事件监听与协议准备已完成。
      if (!isUpdateCheckFailure(error)) {
        throw error;
      }
      logger.warn("内置 LimboAPI 更新检查失败（不影响运行）：{}", rootCause(error).getMessage());
    }
    // LimboAPI 自己的 onPostProxyInitialize 是 ProxyInitializeEvent 的 LAST 监听器，需要在其它插件都完成注册后再执行。
    postInitializeTask =
        server
            .getScheduler()
            .buildTask(owner, () -> invokePostInitialization())
            .delay(Duration.ofMillis(200))
            .schedule();
  }

  private void invokePostInitialization() {
    try {
      invoke("postProxyInitialization", new ProxyInitializeEvent());
    } catch (ReflectiveOperationException error) {
      logger.error("内置 LimboAPI 初始化收尾失败：{}", rootCause(error).getMessage());
    }
  }

  private void invoke(String methodName, Object argument) throws ReflectiveOperationException {
    Method method = limboApi.getClass().getMethod(methodName, argument.getClass());
    try {
      method.invoke(limboApi, argument);
    } catch (InvocationTargetException error) {
      Throwable cause = error.getCause();
      if (cause instanceof ReflectiveOperationException reflective) {
        throw reflective;
      }
      throw new IllegalStateException(methodName + " 失败：" + cause, cause);
    }
  }

  /**
   * LimboAPI 的实现会调用 {@code unregisterListeners(this)}、bStats 等需要 PluginContainer 的 API。
   * 它是被内嵌构造的，Velocity 不知道这个实例，因此把一个最小容器登记进内部映射，让这些调用能正常工作。
   */
  @SuppressWarnings("unchecked")
  private static void registerContainer(ProxyServer server, Object limboApi)
      throws ReflectiveOperationException {
    PluginContainer delegate =
        server
            .getPluginManager()
            .getPlugin("ccnr-control")
            .orElseThrow(() -> new IllegalStateException("找不到本插件的 PluginContainer"));
    PluginContainer container = new EmbeddedContainer(delegate, limboApi);
    Object pluginManager = server.getPluginManager();
    Field field = pluginManager.getClass().getDeclaredField(PLUGIN_INSTANCES_FIELD);
    field.setAccessible(true);
    ((Map<Object, Object>) field.get(pluginManager)).put(limboApi, container);
  }

  @SuppressWarnings("unchecked")
  private void unregisterContainer() {
    try {
      Object pluginManager = server.getPluginManager();
      Field field = pluginManager.getClass().getDeclaredField(PLUGIN_INSTANCES_FIELD);
      field.setAccessible(true);
      ((Map<Object, Object>) field.get(pluginManager)).remove(limboApi);
    } catch (ReflectiveOperationException error) {
      logger.warn("移除内置 LimboAPI 的 PluginContainer 失败：{}", error.getMessage());
    }
  }

  private static Object createMetricsFactory(
      ClassLoader loader, ProxyServer server, Logger logger, Path dataDirectory)
      throws ReflectiveOperationException {
    Class<?> factoryClass = Class.forName(METRICS_FACTORY_CLASS, true, loader);
    Constructor<?> constructor =
        factoryClass.getDeclaredConstructor(ProxyServer.class, Logger.class, Path.class);
    constructor.setAccessible(true);
    return constructor.newInstance(server, logger, dataDirectory);
  }

  private static boolean isUpdateCheckFailure(Throwable error) {
    for (Throwable current = error; current != null; current = current.getCause()) {
      if (current.getMessage() != null
          && current.getMessage().contains("Unable to check for updates")) {
        return true;
      }
      if (current.getCause() == current) {
        break;
      }
    }
    return false;
  }

  private static Throwable rootCause(Throwable error) {
    Throwable current = error;
    while (current.getCause() != null && current.getCause() != current) {
      current = current.getCause();
    }
    return current;
  }

  void shutdown() {
    if (postInitializeTask != null) {
      postInitializeTask.cancel();
      postInitializeTask = null;
    }
    server.getEventManager().unregisterListeners(limboApi);
    unregisterContainer();
  }

  /** 只用于让 Velocity 的 fromInstance(limboApi) 返回一个容器；描述沿用本插件，实例指向 LimboAPI。 */
  private static final class EmbeddedContainer implements PluginContainer {
    private final PluginContainer delegate;
    private final Object instance;

    private EmbeddedContainer(PluginContainer delegate, Object instance) {
      this.delegate = delegate;
      this.instance = instance;
    }

    @Override
    public PluginDescription getDescription() {
      return delegate.getDescription();
    }

    @Override
    public ExecutorService getExecutorService() {
      return delegate.getExecutorService();
    }

    @Override
    public Optional<?> getInstance() {
      return Optional.of(instance);
    }
  }
}
