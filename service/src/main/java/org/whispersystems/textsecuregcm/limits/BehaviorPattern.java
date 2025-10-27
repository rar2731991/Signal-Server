/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.time.Instant;

/**
 * Represents a pattern of user behavior for analysis.
 */
public record BehaviorPattern(
    Instant firstAction,
    int actionCount,
    BehaviorAnalyzer.ActionType lastActionType,
    Instant lastActionTime) {

  public BehaviorPattern(Instant firstAction, int actionCount, BehaviorAnalyzer.ActionType actionType) {
    this(firstAction, actionCount, actionType, firstAction);
  }

  public BehaviorPattern withNewAction(Instant timestamp, BehaviorAnalyzer.ActionType actionType) {
    return new BehaviorPattern(firstAction, actionCount + 1, actionType, timestamp);
  }

  @Override
  public String toString() {
    return String.format("BehaviorPattern{actions=%d, first=%s, last=%s, lastType=%s}",
        actionCount, firstAction, lastActionTime, lastActionType);
  }
}