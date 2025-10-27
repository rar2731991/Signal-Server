/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.time.Instant;

/**
 * Represents a user behavior event for analysis.
 */
public record BehaviorEvent(
    String identifier,
    BehaviorAnalyzer.ActionType actionType,
    Instant timestamp,
    String ipAddress,
    String userAgent) {

  public static BehaviorEvent create(
      final String identifier,
      final BehaviorAnalyzer.ActionType actionType,
      final String ipAddress,
      final String userAgent) {
    return new BehaviorEvent(identifier, actionType, Instant.now(), ipAddress, userAgent);
  }
}