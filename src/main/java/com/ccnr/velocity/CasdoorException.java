// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

/** Casdoor 不可达、鉴权失败或返回不符合预期。绝不包含 token 原文。 */
public class CasdoorException extends Exception {

  private static final long serialVersionUID = 1L;

  public CasdoorException(String message) {
    super(message);
  }

  public CasdoorException(String message, Throwable cause) {
    super(message, cause);
  }
}
