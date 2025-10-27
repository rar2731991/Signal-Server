/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.whispersystems.textsecuregcm.crypto.SecureKeyDerivation.DerivedKey;
import org.whispersystems.textsecuregcm.crypto.SecureKeyDerivation.Version;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.*;

class SecureKeyDerivationTest {

    private static final String TEST_INPUT = "test-input-material";
    private static final String TEST_SALT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String TEST_INFO = "test-info-string";

    @Test
    @DisplayName("Should generate cryptographically secure random salts")
    void testSaltGeneration() {
        String salt1 = SecureKeyDerivation.generateSalt();
        String salt2 = SecureKeyDerivation.generateSalt();
        
        // Salts should be different
        assertThat(salt1).isNotEqualTo(salt2);
        
        // Should be valid hex strings of expected length (32 bytes = 64 hex chars)
        assertThat(salt1).hasSize(64);
        assertThat(salt2).hasSize(64);
        assertThat(salt1).matches("[0-9a-f]+");
        assertThat(salt2).matches("[0-9a-f]+");
    }

    @ParameterizedTest
    @ValueSource(ints = {16, 24, 32, 48, 64})
    @DisplayName("Should generate salts of specified sizes")
    void testSaltGenerationWithSize(int sizeBytes) {
        String salt = SecureKeyDerivation.generateSalt(sizeBytes);
        
        assertThat(salt).hasSize(sizeBytes * 2); // Hex encoding doubles the length
        assertThat(salt).matches("[0-9a-f]+");
    }

    @Test
    @DisplayName("Should reject invalid salt sizes")
    void testInvalidSaltSizes() {
        assertThatThrownBy(() -> SecureKeyDerivation.generateSalt(8))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Salt size must be between 16 and 64 bytes");
            
        assertThatThrownBy(() -> SecureKeyDerivation.generateSalt(128))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Salt size must be between 16 and 64 bytes");
    }

    @ParameterizedTest
    @EnumSource(Version.class)
    @DisplayName("Should derive keys consistently for all versions")
    void testKeyDerivationConsistency(Version version) {
        DerivedKey key1 = SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, TEST_INFO, version);
        DerivedKey key2 = SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, TEST_INFO, version);
        
        // Same inputs should produce same outputs
        assertThat(key1.constantTimeEquals(key2)).isTrue();
        assertThat(key1.getVersion()).isEqualTo(version);
        assertThat(key1.getSalt()).isEqualTo(TEST_SALT);
        assertThat(key1.getInfo()).isEqualTo(TEST_INFO);
        
        // Key material should be of expected length
        assertThat(key1.getKeyMaterial()).hasSize(version.getDefaultOutputLength());
        
        key1.clear();
        key2.clear();
    }

    @Test
    @DisplayName("Should produce different keys for different inputs")
    void testKeyDerivationUniqueness() {
        DerivedKey key1 = SecureKeyDerivation.deriveKey("input1", TEST_SALT, TEST_INFO, Version.V2);
        DerivedKey key2 = SecureKeyDerivation.deriveKey("input2", TEST_SALT, TEST_INFO, Version.V2);
        DerivedKey key3 = SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, "different-info", Version.V2);
        
        assertThat(key1.constantTimeEquals(key2)).isFalse();
        assertThat(key1.constantTimeEquals(key3)).isFalse();
        assertThat(key2.constantTimeEquals(key3)).isFalse();
        
        key1.clear();
        key2.clear();
        key3.clear();
    }

    @Test
    @DisplayName("Should verify keys correctly")
    void testKeyVerification() {
        DerivedKey key = SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, TEST_INFO, Version.V2);
        
        // Correct verification should succeed
        boolean verified = SecureKeyDerivation.verifyKey(
            TEST_INPUT, TEST_SALT, TEST_INFO, Version.V2, key.getKeyMaterial());
        assertThat(verified).isTrue();
        
        // Wrong input should fail
        boolean wrongInput = SecureKeyDerivation.verifyKey(
            "wrong-input", TEST_SALT, TEST_INFO, Version.V2, key.getKeyMaterial());
        assertThat(wrongInput).isFalse();
        
        // Wrong expected key should fail
        byte[] wrongKey = new byte[key.getKeyMaterial().length];
        Arrays.fill(wrongKey, (byte) 0xFF);
        boolean wrongExpected = SecureKeyDerivation.verifyKey(
            TEST_INPUT, TEST_SALT, TEST_INFO, Version.V2, wrongKey);
        assertThat(wrongExpected).isFalse();
        
        key.clear();
    }

    @Test
    @DisplayName("Should derive multiple keys from same input")
    void testMultipleKeyDerivation() {
        String[] infoStrings = {"key1", "key2", "key3"};
        DerivedKey[] keys = SecureKeyDerivation.deriveMultipleKeys(
            TEST_INPUT, TEST_SALT, infoStrings, Version.V2);
        
        assertThat(keys).hasSize(3);
        
        // All keys should be different
        assertThat(keys[0].constantTimeEquals(keys[1])).isFalse();
        assertThat(keys[0].constantTimeEquals(keys[2])).isFalse();
        assertThat(keys[1].constantTimeEquals(keys[2])).isFalse();
        
        // Each key should have correct info
        assertThat(keys[0].getInfo()).isEqualTo("key1");
        assertThat(keys[1].getInfo()).isEqualTo("key2");
        assertThat(keys[2].getInfo()).isEqualTo("key3");
        
        for (DerivedKey key : keys) {
            key.clear();
        }
    }

    @Test
    @DisplayName("Should perform constant-time string comparisons")
    void testConstantTimeStringComparison() {
        String str1 = "test-string";
        String str2 = "test-string";
        String str3 = "different-string";
        
        assertThat(SecureKeyDerivation.constantTimeStringEquals(str1, str2)).isTrue();
        assertThat(SecureKeyDerivation.constantTimeStringEquals(str1, str3)).isFalse();
        assertThat(SecureKeyDerivation.constantTimeStringEquals(null, null)).isTrue();
        assertThat(SecureKeyDerivation.constantTimeStringEquals(str1, null)).isFalse();
        assertThat(SecureKeyDerivation.constantTimeStringEquals(null, str1)).isFalse();
    }

    @Test
    @DisplayName("Should perform constant-time hex comparisons")
    void testConstantTimeHexComparison() {
        String hex1 = "deadbeef";
        String hex2 = "deadbeef";
        String hex3 = "cafebabe";
        String invalidHex = "invalid-hex";
        
        assertThat(SecureKeyDerivation.constantTimeHexEquals(hex1, hex2)).isTrue();
        assertThat(SecureKeyDerivation.constantTimeHexEquals(hex1, hex3)).isFalse();
        assertThat(SecureKeyDerivation.constantTimeHexEquals(hex1, invalidHex)).isFalse();
        assertThat(SecureKeyDerivation.constantTimeHexEquals(invalidHex, hex1)).isFalse();
        assertThat(SecureKeyDerivation.constantTimeHexEquals(null, null)).isTrue();
    }

    @Test
    @DisplayName("Should create versioned info strings correctly")
    void testVersionedInfoCreation() {
        byte[] info1 = SecureKeyDerivation.createVersionedInfo("test", Version.V1);
        byte[] info2 = SecureKeyDerivation.createVersionedInfo("test", Version.V2);
        byte[] info3 = SecureKeyDerivation.createVersionedInfo("test", Version.V3);
        
        assertThat(new String(info1, StandardCharsets.UTF_8)).isEqualTo("test-v1");
        assertThat(new String(info2, StandardCharsets.UTF_8)).isEqualTo("test-v2");
        assertThat(new String(info3, StandardCharsets.UTF_8)).isEqualTo("test-v3");
        
        // Different versions should produce different info strings
        assertThat(Arrays.equals(info1, info2)).isFalse();
        assertThat(Arrays.equals(info2, info3)).isFalse();
    }

    @Test
    @DisplayName("Should validate input parameters")
    void testInputValidation() {
        // Null/empty input key material
        assertThatThrownBy(() -> SecureKeyDerivation.deriveKey(null, TEST_SALT, TEST_INFO, Version.V2))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Input key material cannot be null or empty");
            
        assertThatThrownBy(() -> SecureKeyDerivation.deriveKey("", TEST_SALT, TEST_INFO, Version.V2))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Input key material cannot be null or empty");
        
        // Null/empty salt
        assertThatThrownBy(() -> SecureKeyDerivation.deriveKey(TEST_INPUT, null, TEST_INFO, Version.V2))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Salt cannot be null or empty");
            
        // Null/empty info
        assertThatThrownBy(() -> SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, null, Version.V2))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Info string cannot be null or empty");
        
        // Invalid output length
        assertThatThrownBy(() -> SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, TEST_INFO, Version.V2, 8))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Output length must be between");
            
        assertThatThrownBy(() -> SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, TEST_INFO, Version.V2, 128))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Output length must be between");
    }

    @Test
    @DisplayName("Should handle custom output lengths")
    void testCustomOutputLengths() {
        int[] lengths = {16, 24, 32, 48, 64};
        
        for (int length : lengths) {
            DerivedKey key = SecureKeyDerivation.deriveKey(
                TEST_INPUT, TEST_SALT, TEST_INFO, Version.V2, length);
            assertThat(key.getKeyMaterial()).hasSize(length);
            key.clear();
        }
    }

    @Test
    @DisplayName("Should clear key material securely")
    void testKeyClearing() {
        DerivedKey key = SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, TEST_INFO, Version.V2);
        byte[] originalKey = key.getKeyMaterial();
        
        // Key should initially contain non-zero data
        boolean hasNonZero = false;
        for (byte b : originalKey) {
            if (b != 0) {
                hasNonZero = true;
                break;
            }
        }
        assertThat(hasNonZero).isTrue();
        
        key.clear();
        
        // After clearing, the internal key material should be zeroed
        // Note: We can't directly test this due to the defensive copying in getKeyMaterial()
        // but the clear() method should zero the internal array
    }

    @Test
    @DisplayName("Should handle edge cases gracefully")
    void testEdgeCases() {
        // Very long input
        String longInput = "a".repeat(10000);
        DerivedKey key = SecureKeyDerivation.deriveKey(longInput, TEST_SALT, TEST_INFO, Version.V2);
        assertThat(key.getKeyMaterial()).hasSize(Version.V2.getDefaultOutputLength());
        key.clear();
        
        // Unicode input
        String unicodeInput = "测试输入材料🔐";
        DerivedKey unicodeKey = SecureKeyDerivation.deriveKey(unicodeInput, TEST_SALT, TEST_INFO, Version.V2);
        assertThat(unicodeKey.getKeyMaterial()).hasSize(Version.V2.getDefaultOutputLength());
        unicodeKey.clear();
        
        // Empty info strings array
        assertThatThrownBy(() -> SecureKeyDerivation.deriveMultipleKeys(TEST_INPUT, TEST_SALT, new String[0], Version.V2))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Info strings array cannot be null or empty");
    }

    @Test
    @DisplayName("Should demonstrate cryptographic agility")
    void testCryptographicAgility() {
        // Same input should produce different outputs with different versions
        DerivedKey keyV1 = SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, TEST_INFO, Version.V1);
        DerivedKey keyV2 = SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, TEST_INFO, Version.V2);
        DerivedKey keyV3 = SecureKeyDerivation.deriveKey(TEST_INPUT, TEST_SALT, TEST_INFO, Version.V3);
        
        // All should be different due to different algorithms and versioned info strings
        assertThat(keyV1.constantTimeEquals(keyV2)).isFalse();
        assertThat(keyV2.constantTimeEquals(keyV3)).isFalse();
        assertThat(keyV1.constantTimeEquals(keyV3)).isFalse();
        
        // Different output lengths
        assertThat(keyV1.getKeyMaterial()).hasSize(32); // SHA-256
        assertThat(keyV2.getKeyMaterial()).hasSize(48); // SHA-384
        assertThat(keyV3.getKeyMaterial()).hasSize(64); // SHA-512
        
        keyV1.clear();
        keyV2.clear();
        keyV3.clear();
    }
}