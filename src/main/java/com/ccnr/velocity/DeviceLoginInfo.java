// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

/** Casdoor 设备码：device_code 只留在客户端内部，交给玩家的是 user_code + 验证地址。 */
public record DeviceLoginInfo(
    String deviceCode, String userCode, String verificationUri, int expiresIn, int interval) {}
