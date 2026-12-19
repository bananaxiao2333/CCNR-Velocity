// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PluginConfigTest {

  @TempDir Path directory;

  private Path write(String body) throws IOException {
    Path file = directory.resolve("config.properties");
    Files.writeString(file, body);
    return file;
  }

  private String base() {
    return """
        casdoor-endpoint=https://pass.ccnr.top
        client-id=abc123
        client-secret=secret456
        """;
  }

  @Test
  void loadsDefaults() throws IOException {
    PluginConfig config = PluginConfig.load(write(base()));
    assertEquals("https://pass.ccnr.top", config.casdoorEndpoint());
    assertEquals("abc123", config.clientId());
    assertEquals("secret456", config.clientSecret());
    assertEquals("ccnr", config.organization());
    assertEquals("groups", config.accessAttribute());
    assertEquals(Set.of("ccnr/ccnr_dev"), config.accessAttributeValues());
    assertTrue(config.requireEmailVerified());
    assertTrue(config.rewriteUuid());
    assertFalse(config.showCommandLogin());
    assertFalse(config.maintenanceEnabled());
    assertTrue(config.maintenanceControl());
    assertEquals("auth", config.authServer());
    assertEquals("lobby", config.lobbyServer());
    assertTrue(config.skinEnabled());
    assertEquals(1, config.skinSources().size());
    assertEquals(SkinResolver.SkinSource.Kind.MOJANG, config.skinSources().get(0).kind());
    assertEquals(1500, config.skinTimeoutMillis());
    assertEquals(600, config.skinCacheTtlSeconds());
    assertEquals("请完成验证以确认登录", config.messages().text(Messages.LOGIN_HEADING));
  }

  @Test
  void loadsExplicitValues() throws IOException {
    PluginConfig config =
        PluginConfig.load(
            write(
                base()
                    + """
        organization=org2
        access-attribute=is_staff
        access-values=AAA,BBB
        require-email-verified=false
        rewrite-uuid=false
        login.show-command=true
        maintenance.enabled=true
        maintenance.control=false
        maintenance.values=VIP
        timeout-millis=1500
        user-cache-ttl-seconds=30
        auth-server=gate
        lobby-server=main
        """));
    assertEquals("org2", config.organization());
    assertEquals("is_staff", config.accessAttribute());
    assertEquals(Set.of("AAA", "BBB"), config.accessAttributeValues());
    assertFalse(config.requireEmailVerified());
    assertFalse(config.rewriteUuid());
    assertTrue(config.showCommandLogin());
    assertTrue(config.maintenanceEnabled());
    assertFalse(config.maintenanceControl());
    assertEquals(Set.of("VIP"), config.maintenanceGroups());
    assertEquals(1500, config.timeoutMillis());
    assertEquals(30, config.userCacheTtlSeconds());
    assertEquals("gate", config.authServer());
    assertEquals("main", config.lobbyServer());
  }

  @Test
  void preservesValueCase() throws IOException {
    PluginConfig config = PluginConfig.load(write(base() + "access-values=MixedCase_TOKEN\n"));
    assertTrue(config.accessAttributeValues().contains("MixedCase_TOKEN"));
  }

  @Test
  void loadsMessageOverridesFromSameFile() throws IOException {
    PluginConfig config =
        PluginConfig.load(
            write(
                base()
                    + """
        message.login.heading=Verify to sign in
        message.login.command=/verify {code}
        message.error.access-denied=Not allowed
        """));
    assertEquals("Verify to sign in", config.messages().text(Messages.LOGIN_HEADING));
    assertEquals(
        "/verify ABCD", config.messages().format(Messages.LOGIN_COMMAND, Map.of("code", "ABCD")));
    assertEquals("Not allowed", config.messages().text(Messages.ERROR_ACCESS_DENIED));
  }

  @Test
  void rejectsMissingClientId() throws IOException {
    Path file =
        write(
            """
        casdoor-endpoint=https://pass.ccnr.top
        client-secret=x
        """);
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> PluginConfig.load(file));
    assertTrue(error.getMessage().contains("client-id"));
  }

  @Test
  void rejectsBadEndpoint() throws IOException {
    Path file =
        write(
            """
        casdoor-endpoint=ftp://pass.ccnr.top
        client-id=x
        client-secret=y
        """);
    assertThrows(IllegalArgumentException.class, () -> PluginConfig.load(file));
  }

  @Test
  void rejectsOutOfRangeTimeout() throws IOException {
    Path file = write(base() + "timeout-millis=1\n");
    assertThrows(IllegalArgumentException.class, () -> PluginConfig.load(file));
  }

  @Test
  void rejectsSameAuthAndLobbyServer() throws IOException {
    Path file = write(base() + "auth-server=lobby\nlobby-server=lobby\n");
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> PluginConfig.load(file));
    assertTrue(error.getMessage().contains("不能相同"));
  }

  @Test
  void rejectsNonBooleanFailOpen() throws IOException {
    Path file = write(base() + "fail-open=maybe\n");
    assertThrows(IllegalArgumentException.class, () -> PluginConfig.load(file));
  }

  @Test
  void rejectsBadAttribute() throws IOException {
    Path file = write(base() + "access-attribute=bad name!\n");
    assertThrows(IllegalArgumentException.class, () -> PluginConfig.load(file));
  }
}
