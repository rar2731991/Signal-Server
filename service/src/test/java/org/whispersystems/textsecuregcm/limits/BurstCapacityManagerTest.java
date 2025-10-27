/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.util.MockUtils;
import org.whispersystems.textsecuregcm.util.MutableClock;

public class BurstCapacityManagerTest {

  private MutableClock clock;
  private ScheduledExecutorService cleanupExecutor;
  private BurstCapacityManager burstCapacityManager;

  @BeforeEach
  void setUp() {
    clock = MockUtils.mutableClock(0);
    cleanupExecutor = mock(ScheduledExecutorService.class);
    
    burstCapacityManager = new BurstCapacityManager(
        50, // maxBurstSize
        Duration.ofSeconds(10), // burstRefillDuration
        Duration.ofMinutes(5), // bucketExpirationTime
        clock,
        cleanupExecutor
    );
  }

  @Test
  void testInitialBurstTokensAvailable() {
    // Initially, all burst tokens should be available
    assertEquals(50, burstCapacityManager.getAvailableBurstTokens("test-key"));
    assertTrue(burstCapacityManager.hasAvailableBurstTokens("test-key", 50));
    assertTrue(burstCapacityManager.hasAvailableBurstTokens("test-key", 25));
  }

  @Test
  void testConsumeBurstTokens() {
    String key = "test-key";
    
    // Consume some burst tokens
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key, 20));
    assertEquals(30, burstCapacityManager.getAvailableBurstTokens(key));
    
    // Consume more tokens
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key, 15));
    assertEquals(15, burstCapacityManager.getAvailableBurstTokens(key));
    
    // Try to consume more than available
    assertFalse(burstCapacityManager.tryConsumeBurstTokens(key, 20));
    assertEquals(15, burstCapacityManager.getAvailableBurstTokens(key)); // Should remain unchanged
  }

  @Test
  void testBurstTokenRefill() {
    String key = "test-key";
    
    // Consume all burst tokens
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key, 50));
    assertEquals(0, burstCapacityManager.getAvailableBurstTokens(key));
    
    // Advance time by refill duration
    clock.incrementSeconds(10);
    
    // One token should be refilled
    assertEquals(1, burstCapacityManager.getAvailableBurstTokens(key));
    
    // Advance time by multiple refill periods
    clock.incrementSeconds(100); // 10 more refill periods
    
    // Should be back to maximum
    assertEquals(50, burstCapacityManager.getAvailableBurstTokens(key));
  }

  @Test
  void testPartialRefill() {
    String key = "test-key";
    
    // Consume some tokens
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key, 30));
    assertEquals(20, burstCapacityManager.getAvailableBurstTokens(key));
    
    // Advance time by half refill duration
    clock.incrementSeconds(5);
    
    // No tokens should be refilled yet (need full refill duration)
    assertEquals(20, burstCapacityManager.getAvailableBurstTokens(key));
    
    // Advance time to complete one refill period
    clock.incrementSeconds(5);
    
    // One token should be refilled
    assertEquals(21, burstCapacityManager.getAvailableBurstTokens(key));
  }

  @Test
  void testMaximumRefillLimit() {
    String key = "test-key";
    
    // Start with full tokens
    assertEquals(50, burstCapacityManager.getAvailableBurstTokens(key));
    
    // Advance time significantly
    clock.incrementSeconds(1000);
    
    // Should not exceed maximum
    assertEquals(50, burstCapacityManager.getAvailableBurstTokens(key));
  }

  @Test
  void testClearBurstTokens() {
    String key = "test-key";
    
    // Consume some tokens
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key, 20));
    assertEquals(30, burstCapacityManager.getAvailableBurstTokens(key));
    
    // Clear tokens
    burstCapacityManager.clearBurstTokens(key);
    
    // Should be back to full capacity
    assertEquals(50, burstCapacityManager.getAvailableBurstTokens(key));
  }

  @Test
  void testZeroAmountConsumption() {
    String key = "test-key";
    
    // Consuming zero tokens should always succeed
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key, 0));
    assertTrue(burstCapacityManager.hasAvailableBurstTokens(key, 0));
    
    // Available tokens should remain unchanged
    assertEquals(50, burstCapacityManager.getAvailableBurstTokens(key));
  }

  @Test
  void testNegativeAmountConsumption() {
    String key = "test-key";
    
    // Consuming negative tokens should always succeed
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key, -5));
    assertTrue(burstCapacityManager.hasAvailableBurstTokens(key, -5));
    
    // Available tokens should remain unchanged
    assertEquals(50, burstCapacityManager.getAvailableBurstTokens(key));
  }

  @Test
  void testMultipleKeys() {
    String key1 = "test-key-1";
    String key2 = "test-key-2";
    
    // Consume tokens from first key
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key1, 20));
    assertEquals(30, burstCapacityManager.getAvailableBurstTokens(key1));
    
    // Second key should still have full capacity
    assertEquals(50, burstCapacityManager.getAvailableBurstTokens(key2));
    
    // Consume tokens from second key
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key2, 10));
    assertEquals(40, burstCapacityManager.getAvailableBurstTokens(key2));
    
    // First key should be unchanged
    assertEquals(30, burstCapacityManager.getAvailableBurstTokens(key1));
  }

  @Test
  void testHasAvailableTokensWithoutConsumption() {
    String key = "test-key";
    
    // Check availability without consuming
    assertTrue(burstCapacityManager.hasAvailableBurstTokens(key, 25));
    assertEquals(50, burstCapacityManager.getAvailableBurstTokens(key)); // Should remain unchanged
    
    // Consume some tokens
    assertTrue(burstCapacityManager.tryConsumeBurstTokens(key, 40));
    assertEquals(10, burstCapacityManager.getAvailableBurstTokens(key));
    
    // Check availability
    assertTrue(burstCapacityManager.hasAvailableBurstTokens(key, 10));
    assertFalse(burstCapacityManager.hasAvailableBurstTokens(key, 11));
    assertEquals(10, burstCapacityManager.getAvailableBurstTokens(key)); // Should remain unchanged
  }
}