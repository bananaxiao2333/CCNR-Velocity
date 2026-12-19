// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SkinResolverTest {

  private static JsonObject json(String body) {
    return JsonParser.parseString(body).getAsJsonObject();
  }

  @Test
  void extractsTexturesFromMojangProfile() {
    JsonObject obj =
        json(
            """
            {
              "id": "069a79f444e94726a5befca90e38aaf5",
              "name": "Notch",
              "properties": [
                {"name": "textures", "value": "BASE64VALUE", "signature": "SIG"},
                {"name": "other", "value": "x", "signature": ""}
              ]
            }
            """);
    Optional<SkinResolver.Textures> result = SkinResolver.texturesFromProfile(obj);
    assertTrue(result.isPresent());
    assertEquals("BASE64VALUE", result.get().value());
    assertEquals("SIG", result.get().signature());
  }

  @Test
  void returnsEmptyWhenNoTexturesOrLegacyFormat() {
    assertFalse(SkinResolver.texturesFromProfile(json("{\"properties\":[]}")).isPresent());

    // 有些第三方站用顶层 textures 字符串而不是 properties 数组 —— 当前不支持，保持默认皮肤。
    assertFalse(SkinResolver.texturesFromProfile(json("{\"textures\":\"BASE64\"}")).isPresent());
  }

  @Test
  void encodesSkinUrlIntoStandardTextures() {
    String value = SkinResolver.encodeTexturesValue("https://littleskin.cn/skin/dev.png");
    String decoded = new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
    assertTrue(decoded.contains("\"textures\""));
    assertTrue(decoded.contains("https://littleskin.cn/skin/dev.png"));
  }
}
