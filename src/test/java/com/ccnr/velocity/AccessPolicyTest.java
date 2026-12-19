// Copyright (c) 2026 CCNR
// SPDX-License-Identifier: MIT
package com.ccnr.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class AccessPolicyTest {

  private static CasdoorUser user(
      boolean verified, boolean forbidden, String attribute, String value) {
    return CasdoorUser.builder()
        .userId("ccnr/tester")
        .uuid("80ea8191-5433-4c32-813b-38b38024b971")
        .name("tester")
        .emailVerified(verified)
        .forbidden(forbidden)
        .attribute(attribute, value)
        .build();
  }

  @Test
  void allowsMatchingAttribute() {
    AccessPolicy policy = new AccessPolicy("is_dev", Set.of("23hWLhwJ9kTeQlHA"), true);
    AccessPolicy.Result result = policy.evaluate(user(true, false, "is_dev", "23hWLhwJ9kTeQlHA"));
    assertTrue(result.allowed());
    assertEquals("ALLOWED", result.reason());
  }

  @Test
  void deniesWrongAttributeValue() {
    AccessPolicy policy = new AccessPolicy("is_dev", Set.of("23hWLhwJ9kTeQlHA"), true);
    AccessPolicy.Result result = policy.evaluate(user(true, false, "is_dev", "wrong"));
    assertFalse(result.allowed());
    assertEquals("NOT_ALLOWED", result.reason());
  }

  @Test
  void deniesMissingAttribute() {
    AccessPolicy policy = new AccessPolicy("is_dev", Set.of("23hWLhwJ9kTeQlHA"), true);
    AccessPolicy.Result result = policy.evaluate(user(true, false, "group", "dev"));
    assertFalse(result.allowed());
  }

  @Test
  void deniesUnverifiedEmail() {
    AccessPolicy policy = new AccessPolicy("is_dev", Set.of("23hWLhwJ9kTeQlHA"), true);
    AccessPolicy.Result result = policy.evaluate(user(false, false, "is_dev", "23hWLhwJ9kTeQlHA"));
    assertFalse(result.allowed());
    assertEquals("EMAIL_UNVERIFIED", result.reason());
  }

  @Test
  void allowsUnverifiedWhenNotRequired() {
    AccessPolicy policy = new AccessPolicy("is_dev", Set.of("23hWLhwJ9kTeQlHA"), false);
    assertTrue(policy.evaluate(user(false, false, "is_dev", "23hWLhwJ9kTeQlHA")).allowed());
  }

  @Test
  void deniesForbiddenFirst() {
    AccessPolicy policy = new AccessPolicy("is_dev", Set.of("23hWLhwJ9kTeQlHA"), true);
    AccessPolicy.Result result = policy.evaluate(user(false, true, "is_dev", "23hWLhwJ9kTeQlHA"));
    assertFalse(result.allowed());
    assertEquals("BANNED", result.reason());
  }

  @Test
  void valueMatchIsCaseSensitive() {
    AccessPolicy policy = new AccessPolicy("is_dev", Set.of("23hWLhwJ9kTeQlHA"), true);
    assertFalse(policy.evaluate(user(true, false, "is_dev", "23hwlhwj9kteqlha")).allowed());
  }

  @Test
  void builderAccumulatesMultipleAttributeSources() {
    CasdoorUser user =
        CasdoorUser.builder()
            .attribute("is_dev", "A")
            .attributes("is_dev", java.util.List.of("B", "C"))
            .build();
    assertTrue(user.matches("is_dev", Set.of("B")));
    assertTrue(user.matches("is_dev", Set.of("C")));
  }
}
