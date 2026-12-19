// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CasdoorClientTest {

  private static JsonObject json(String body) {
    return JsonParser.parseString(body).getAsJsonObject();
  }

  @Test
  void parsesUuidAndTopLevelAttribute() {
    JsonObject obj =
        json(
            """
            {
              "id": "80ea8191-5433-4c32-813b-38b38024b971",
              "name": "dev_user",
              "displayName": "Dev",
              "emailVerified": true,
              "isForbidden": false,
              "is_dev": "23hWLhwJ9kTeQlHA"
            }
            """);
    CasdoorUser user = CasdoorClient.parseUser(obj, "fallback");
    assertEquals("80ea8191-5433-4c32-813b-38b38024b971", user.uuid());
    assertTrue(user.emailVerified());
    assertTrue(user.matches("is_dev", Set.of("23hWLhwJ9kTeQlHA")));
  }

  @Test
  void parsesOwnerPrefixedGroupForAllowRule() {
    // 真实 Casdoor 数据：标记放在 groups 里，值带 owner 前缀。
    JsonObject obj =
        json(
            """
            {
              "id": "f8507977-02d3-44e2-b055-50de15773379",
              "name": "bananaxiao2333",
              "emailVerified": true,
              "isForbidden": false,
              "groups": ["ccnr/ccnr_dev"],
              "roles": []
            }
            """);
    CasdoorUser user = CasdoorClient.parseUser(obj, "fallback");
    assertTrue(user.matches("groups", Set.of("ccnr/ccnr_dev")));
    assertFalse(user.matches("groups", Set.of("ccnr_dev"))); // 必须带 owner 前缀，精确匹配

    // 端到端：真实用户结构经放行规则判定应为 ALLOWED。
    AccessPolicy policy = new AccessPolicy("groups", Set.of("ccnr/ccnr_dev"), true);
    assertTrue(policy.evaluate(user).allowed());
  }

  @Test
  void parsesAttributeFromProperties() {
    JsonObject obj =
        json(
            """
            {
              "id": "ccnr/dev_user",
              "name": "dev_user",
              "emailVerified": true,
              "properties": {"is_dev": "23hWLhwJ9kTeQlHA"}
            }
            """);
    CasdoorUser user = CasdoorClient.parseUser(obj, "fallback");
    assertEquals("", user.uuid());
    assertTrue(user.matches("is_dev", Set.of("23hWLhwJ9kTeQlHA")));
  }

  @Test
  void parsesAttributeFromCustom() {
    JsonObject obj =
        json(
            """
            {
              "id": "80ea8191-5433-4c32-813b-38b38024b971",
              "name": "dev_user",
              "custom": "23hWLhwJ9kTeQlHA"
            }
            """);
    CasdoorUser user = CasdoorClient.parseUser(obj, "fallback");
    // custom 原样作为属性名 "custom"，判定应查 access-attribute=custom。
    assertTrue(user.matches("custom", Set.of("23hWLhwJ9kTeQlHA")));
  }

  @Test
  void parsesGroupsAndRoleObjects() {
    JsonObject obj =
        json(
            """
            {
              "id": "80ea8191-5433-4c32-813b-38b38024b971",
              "name": "tester",
              "groups": ["dev", "ops"],
              "roles": [{"name": "Admin"}]
            }
            """);
    CasdoorUser user = CasdoorClient.parseUser(obj, "fallback");
    assertTrue(user.matches("groups", Set.of("ops")));
    assertTrue(user.matches("roles", Set.of("Admin")));
  }

  @Test
  void forbiddenWhenDeleted() {
    JsonObject obj =
        json(
            """
            {"id": "x", "name": "x", "isForbidden": true, "isDeleted": false}
            """);
    assertTrue(CasdoorClient.parseUser(obj, "x").forbidden());
  }

  @Test
  void jwtClaimsDecodesBase64Url() throws Exception {
    String payload = "{\"owner\":\"ccnr\",\"preferred_username\":\"dev_user\"}";
    String encoded =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    String token = "header." + encoded + ".sig";
    JsonObject claims = CasdoorClient.jwtClaims(token);
    assertEquals("ccnr", claims.get("owner").getAsString());
    assertEquals("dev_user", claims.get("preferred_username").getAsString());
  }

  @Test
  void jwtClaimsRejectsMalformedToken() {
    assertThrows(CasdoorException.class, () -> CasdoorClient.jwtClaims("not-a-jwt"));
  }

  @Test
  void missingAttributeDoesNotMatch() {
    JsonObject obj = json("{\"id\": \"x\", \"name\": \"x\"}");
    CasdoorUser user = CasdoorClient.parseUser(obj, "x");
    assertFalse(user.matches("is_dev", Set.of("23hWLhwJ9kTeQlHA")));
  }
}
