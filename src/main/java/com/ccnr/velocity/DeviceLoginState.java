// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

/** 一次设备码轮询的结果。APPROVED 时带已解析的 Casdoor 用户。 */
public record DeviceLoginState(State state, CasdoorUser user, String message) {

  public enum State {
    PENDING,
    APPROVED,
    DENIED,
    EXPIRED,
    UNKNOWN
  }

  public static DeviceLoginState pending() {
    return new DeviceLoginState(State.PENDING, null, "");
  }

  public static DeviceLoginState approved(CasdoorUser user) {
    return new DeviceLoginState(State.APPROVED, user, "");
  }

  public static DeviceLoginState failed(State state, String message) {
    return new DeviceLoginState(state, null, message);
  }
}
