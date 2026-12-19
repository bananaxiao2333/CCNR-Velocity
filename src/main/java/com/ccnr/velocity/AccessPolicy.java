// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import java.util.Set;

/**
 * 放行判定：纯逻辑，不碰网络。
 *
 * <p>顺序：禁用/删除 -> 邮箱未验证 -> 关键属性匹配。属性名与期望值全部来自配置， 因此换一个属性（如从 group 改为 is_dev）只改配置不改代码。
 */
public final class AccessPolicy {

  private final String attribute;
  private final Set<String> allowedValues;
  private final boolean requireEmailVerified;

  public AccessPolicy(PluginConfig config) {
    this(config.accessAttribute(), config.accessAttributeValues(), config.requireEmailVerified());
  }

  public AccessPolicy(String attribute, Set<String> allowedValues, boolean requireEmailVerified) {
    this.attribute = attribute;
    this.allowedValues = Set.copyOf(allowedValues);
    this.requireEmailVerified = requireEmailVerified;
  }

  /**
   * 返回可放行原因；不可放行时返回 deny 原因码。
   *
   * @param enforceAttribute 是否做属性管制。平时传 false（只查禁用/邮箱，放行所有合法用户）； 维护期联动开启时传 true（再按放行值过滤进服资格）。
   */
  public Result evaluate(CasdoorUser user, boolean enforceAttribute) {
    if (user.forbidden()) {
      return Result.deny("BANNED", "账号已被禁用");
    }
    if (requireEmailVerified && !user.emailVerified()) {
      return Result.deny("EMAIL_UNVERIFIED", "邮箱未验证");
    }
    if (enforceAttribute && !user.matches(attribute, allowedValues)) {
      return Result.deny("NOT_ALLOWED", "你没有进入服务器");
    }
    return Result.allow();
  }

  /** 兼容旧调用：始终做属性管制。 */
  public Result evaluate(CasdoorUser user) {
    return evaluate(user, true);
  }

  public record Result(boolean allowed, String reason, String message) {
    public static Result allow() {
      return new Result(true, "ALLOWED", "");
    }

    public static Result deny(String reason, String message) {
      return new Result(false, reason, message);
    }
  }
}
