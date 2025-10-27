/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

/**
 * Represents different user tiers for hierarchical rate limiting.
 * Each tier has different rate limiting characteristics and privileges.
 */
public enum UserTier {
  
  /**
   * Free tier users with standard rate limits.
   */
  FREE(1.0, "free"),
  
  /**
   * Premium users with higher rate limits.
   */
  PREMIUM(2.0, "premium"),
  
  /**
   * Enterprise users with the highest rate limits.
   */
  ENTERPRISE(5.0, "enterprise"),
  
  /**
   * Internal/system users with minimal rate limiting.
   */
  INTERNAL(10.0, "internal");

  private final double multiplier;
  private final String identifier;

  UserTier(final double multiplier, final String identifier) {
    this.multiplier = multiplier;
    this.identifier = identifier;
  }

  /**
   * Gets the rate limit multiplier for this tier.
   * Higher values mean more permissive rate limits.
   * 
   * @return the multiplier to apply to base rate limits
   */
  public double getMultiplier() {
    return multiplier;
  }

  /**
   * Gets the string identifier for this tier.
   * 
   * @return the tier identifier
   */
  public String getIdentifier() {
    return identifier;
  }

  /**
   * Parses a user tier from its string identifier.
   * 
   * @param identifier the tier identifier
   * @return the corresponding UserTier, or FREE if not found
   */
  public static UserTier fromIdentifier(final String identifier) {
    if (identifier == null) {
      return FREE;
    }
    
    for (final UserTier tier : values()) {
      if (tier.identifier.equalsIgnoreCase(identifier)) {
        return tier;
      }
    }
    
    return FREE;
  }
}