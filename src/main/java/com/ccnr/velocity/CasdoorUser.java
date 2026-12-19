// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Casdoor 用户投影：保留用于 UUID 改写的 uuid，以及一组可配置的属性。
 *
 * <p>属性以 {@code 属性名 -> 候选值集合} 保存，来源可以是 JWT claims、get-user 顶层字段、 properties 映射或 custom* 字段。放行时取
 * {@link #matches(String, Set)} 判断，因此新增属性 只需在配置里改 access-attribute，不必改代码。
 */
public record CasdoorUser(
    String userId,
    String uuid,
    String name,
    String displayName,
    boolean emailVerified,
    boolean forbidden,
    Map<String, Set<String>> attributes) {

  /** 属性值精确匹配（大小写敏感）。命中任一候选值即通过。 */
  public boolean matches(String attribute, Set<String> expectedValues) {
    Set<String> actual = attributes.get(attribute);
    if (actual == null || actual.isEmpty()) {
      return false;
    }
    for (String value : actual) {
      if (expectedValues.contains(value)) {
        return true;
      }
    }
    return false;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** 属性收集器：同名属性可累加多个来源的值。 */
  public static final class Builder {
    private String userId = "";
    private String uuid = "";
    private String name = "";
    private String displayName = "";
    private boolean emailVerified;
    private boolean forbidden;
    private final Map<String, Set<String>> attributes = new LinkedHashMap<>();

    public Builder userId(String value) {
      this.userId = value;
      return this;
    }

    public Builder uuid(String value) {
      this.uuid = value;
      return this;
    }

    public Builder name(String value) {
      this.name = value;
      return this;
    }

    public Builder displayName(String value) {
      this.displayName = value;
      return this;
    }

    public Builder emailVerified(boolean value) {
      this.emailVerified = value;
      return this;
    }

    public Builder forbidden(boolean value) {
      this.forbidden = value;
      return this;
    }

    public Builder attribute(String key, String value) {
      if (key != null && !key.isBlank() && value != null && !value.isBlank()) {
        attributes.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(value.trim());
      }
      return this;
    }

    public Builder attributes(String key, Iterable<String> values) {
      if (key != null && !key.isBlank() && values != null) {
        for (String value : values) {
          attribute(key, value);
        }
      }
      return this;
    }

    public CasdoorUser build() {
      return new CasdoorUser(
          userId, uuid, name, displayName, emailVerified, forbidden, Map.copyOf(attributes));
    }
  }
}
