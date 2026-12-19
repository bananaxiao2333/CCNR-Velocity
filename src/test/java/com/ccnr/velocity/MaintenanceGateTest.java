// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class MaintenanceGateTest {

  @TempDir Path directory;

  private PluginConfig config(boolean link, boolean control, String stateFile) throws IOException {
    String body =
        "casdoor-endpoint=https://pass.ccnr.top\n"
            + "client-id=abc\n"
            + "client-secret=xyz\n"
            + "maintenance.enabled="
            + link
            + "\n"
            + "maintenance.control="
            + control
            + "\n"
            + "maintenance.values=ccnr/ccnr_dev\n";
    if (!stateFile.isEmpty()) {
      body += "maintenance.state-file=" + stateFile + "\n";
    }
    Path file = directory.resolve("config-" + System.nanoTime() + ".properties");
    Files.writeString(file, body);
    return PluginConfig.load(file);
  }

  private CasdoorUser user(boolean dev) {
    return CasdoorUser.builder()
        .uuid("f8507977-02d3-44e2-b055-50de15773379")
        .emailVerified(true)
        .attributes("groups", dev ? List.of("ccnr/ccnr_dev") : List.of("ccnr/other"))
        .build();
  }

  private MaintenanceGate gate(PluginConfig config) {
    return new MaintenanceGate(config, null, LoggerFactory.getLogger(MaintenanceGateTest.class));
  }

  @Test
  void notLinkedReadsStateFile() throws IOException {
    Path state = directory.resolve("maint.state");
    Files.writeString(state, "true");
    MaintenanceGate gate = gate(config(false, true, state.toString()));
    assertTrue(gate.active());
    assertTrue(gate.enforcing()); // 维护中 + 管制开启
  }

  @Test
  void controlOffNeverEnforcesEvenInMaintenance() throws IOException {
    Path state = directory.resolve("maint2.state");
    Files.writeString(state, "true");
    MaintenanceGate gate = gate(config(false, false, state.toString()));
    assertTrue(gate.active()); // 维护中
    assertFalse(gate.enforcing()); // 但管制关闭 -> 不管制
  }

  @Test
  void nonMaintenanceNeverEnforces() throws IOException {
    Path state = directory.resolve("maint3.state");
    Files.writeString(state, "false");
    MaintenanceGate gate = gate(config(false, true, state.toString()));
    assertFalse(gate.active());
    assertFalse(gate.enforcing());
  }

  @Test
  void allowsChecksMaintenanceValue() throws IOException {
    MaintenanceGate gate = gate(config(false, true, ""));
    assertTrue(gate.allows(user(true)));
    assertFalse(gate.allows(user(false)));
  }

  @Test
  void linkedWithoutApiFallsBackToNonMaintenance() throws IOException {
    // link=true 但没有 ProxyServer/API（测试环境），安全降级为非维护，不误伤玩家。
    MaintenanceGate gate = gate(config(true, true, ""));
    assertTrue(gate.linked());
    assertFalse(gate.active());
    assertFalse(gate.enforcing());
  }

  @Test
  void notLinkedReportsFalse() throws IOException {
    MaintenanceGate gate = gate(config(false, true, ""));
    assertFalse(gate.linked());
  }

  @Test
  void whitelistWithoutApiIsSafeNoop() throws IOException {
    // 没有 Maintenance 插件/API 时白名单操作静默降级，绝不能抛异常影响登录链路。
    MaintenanceGate gate = gate(config(true, true, ""));
    UUID uuid = UUID.fromString("f8507977-02d3-44e2-b055-50de15773379");
    assertFalse(gate.whitelist(uuid, "player"));
    gate.unwhitelist(uuid);
  }

  @Test
  void noMaintenanceNeverEnforcesWithoutStateFile() throws IOException {
    // 联动关闭且没有状态文件：按非维护处理，不拦截任何玩家。
    MaintenanceGate gate = gate(config(false, true, ""));
    assertFalse(gate.active());
    assertFalse(gate.enforcing());
  }
}
