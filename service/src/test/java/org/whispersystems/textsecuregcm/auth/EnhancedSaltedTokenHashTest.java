/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.auth;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.whispersystems.textsecuregcm.crypto.SecureKeyDerivation.Version;

import static org.assertj.core.api.Assertions.*;

class EnhancedSaltedTokenHashTest {

    private static final String TEST_TOKEN = "test-auth-token-12345";
    private static final String DIFFERENT_TOKEN = "different-token-67890";

    @Test
    @DisplayName("Should generate token hashes with current version")
    void testTokenHashGeneration() {
        EnhancedSaltedTokenHash hash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN);
        
        assertThat(hash.hash()).isNotNull();
        assertThat(hash.salt()).isNotNull();
        assertThat(hash.version()).isEqualTo(Version.V2); // Current version
        assertThat(hash.salt()).hasSize(64); // 32 bytes in hex = 64 chars
        assertThat(hash.salt()).matches("[0-9a-f]+");
    }

    @ParameterizedTest
    @EnumSource(Version.class)
    @DisplayName("Should generate token hashes for all versions")
    void testTokenHashGenerationAllVersions(Version version) {
        EnhancedSaltedTokenHash hash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, version);
        
        assertThat(hash.version()).isEqualTo(version);
        assertThat(hash.hash()).startsWith(version.getVersionNumber() + ".");
        assertThat(hash.verify(TEST_TOKEN)).isTrue();
        assertThat(hash.verify(DIFFERENT_TOKEN)).isFalse();
    }

    @Test
    @DisplayName("Should verify tokens correctly")
    void testTokenVerification() {
        EnhancedSaltedTokenHash hash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN);
        
        // Correct token should verify
        assertThat(hash.verify(TEST_TOKEN)).isTrue();
        
        // Wrong token should not verify
        assertThat(hash.verify(DIFFERENT_TOKEN)).isFalse();
        assertThat(hash.verify("")).isFalse();
        assertThat(hash.verify(null)).isFalse();
    }

    @Test
    @DisplayName("Should perform constant-time verification")
    void testConstantTimeVerification() {
        EnhancedSaltedTokenHash hash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN);
        
        // Both methods should give same results
        assertThat(hash.verify(TEST_TOKEN)).isEqualTo(hash.verifyConstantTime(TEST_TOKEN));
        assertThat(hash.verify(DIFFERENT_TOKEN)).isEqualTo(hash.verifyConstantTime(DIFFERENT_TOKEN));
        assertThat(hash.verify(null)).isEqualTo(hash.verifyConstantTime(null));
    }

    @Test
    @DisplayName("Should create from existing hash data")
    void testFromExisting() {
        EnhancedSaltedTokenHash original = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V2);
        
        EnhancedSaltedTokenHash recreated = EnhancedSaltedTokenHash.fromExisting(
            original.hash(), original.salt());
        
        assertThat(recreated.version()).isEqualTo(Version.V2);
        assertThat(recreated.hash()).isEqualTo(original.hash());
        assertThat(recreated.salt()).isEqualTo(original.salt());
        assertThat(recreated.verify(TEST_TOKEN)).isTrue();
    }

    @Test
    @DisplayName("Should detect version from hash prefix")
    void testVersionDetection() {
        EnhancedSaltedTokenHash hashV1 = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V1);
        EnhancedSaltedTokenHash hashV2 = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V2);
        EnhancedSaltedTokenHash hashV3 = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V3);
        
        EnhancedSaltedTokenHash recreatedV1 = EnhancedSaltedTokenHash.fromExisting(
            hashV1.hash(), hashV1.salt());
        EnhancedSaltedTokenHash recreatedV2 = EnhancedSaltedTokenHash.fromExisting(
            hashV2.hash(), hashV2.salt());
        EnhancedSaltedTokenHash recreatedV3 = EnhancedSaltedTokenHash.fromExisting(
            hashV3.hash(), hashV3.salt());
        
        assertThat(recreatedV1.version()).isEqualTo(Version.V1);
        assertThat(recreatedV2.version()).isEqualTo(Version.V2);
        assertThat(recreatedV3.version()).isEqualTo(Version.V3);
    }

    @Test
    @DisplayName("Should identify hashes that need upgrade")
    void testNeedsUpgrade() {
        EnhancedSaltedTokenHash currentHash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V2);
        EnhancedSaltedTokenHash olderHash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V1);
        
        assertThat(currentHash.needsUpgrade()).isFalse();
        assertThat(olderHash.needsUpgrade()).isTrue();
    }

    @Test
    @DisplayName("Should upgrade hashes to current version")
    void testHashUpgrade() {
        EnhancedSaltedTokenHash oldHash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V1);
        assertThat(oldHash.needsUpgrade()).isTrue();
        
        EnhancedSaltedTokenHash upgradedHash = oldHash.upgradeIfNeeded(TEST_TOKEN);
        
        assertThat(upgradedHash.version()).isEqualTo(Version.V2); // Current version
        assertThat(upgradedHash.needsUpgrade()).isFalse();
        assertThat(upgradedHash.verify(TEST_TOKEN)).isTrue();
        assertThat(upgradedHash.verify(DIFFERENT_TOKEN)).isFalse();
    }

    @Test
    @DisplayName("Should not upgrade current version hashes")
    void testNoUpgradeNeeded() {
        EnhancedSaltedTokenHash currentHash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V2);
        EnhancedSaltedTokenHash result = currentHash.upgradeIfNeeded(TEST_TOKEN);
        
        // Should return the same instance
        assertThat(result).isSameAs(currentHash);
    }

    @Test
    @DisplayName("Should fail upgrade with wrong token")
    void testUpgradeWithWrongToken() {
        EnhancedSaltedTokenHash oldHash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V1);
        
        assertThatThrownBy(() -> oldHash.upgradeIfNeeded(DIFFERENT_TOKEN))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Token verification failed during upgrade");
    }

    @Test
    @DisplayName("Should fail upgrade without token")
    void testUpgradeWithoutToken() {
        EnhancedSaltedTokenHash oldHash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V1);
        
        assertThatThrownBy(() -> oldHash.upgradeIfNeeded(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Token required for hash upgrade");
    }

    @Test
    @DisplayName("Should report correct strength levels")
    void testStrengthLevels() {
        EnhancedSaltedTokenHash hashV1 = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V1);
        EnhancedSaltedTokenHash hashV2 = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V2);
        EnhancedSaltedTokenHash hashV3 = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V3);
        
        assertThat(hashV1.getStrengthLevel()).isEqualTo(1);
        assertThat(hashV2.getStrengthLevel()).isEqualTo(2);
        assertThat(hashV3.getStrengthLevel()).isEqualTo(3);
        
        // Higher version should have higher strength
        assertThat(hashV2.getStrengthLevel()).isGreaterThan(hashV1.getStrengthLevel());
        assertThat(hashV3.getStrengthLevel()).isGreaterThan(hashV2.getStrengthLevel());
    }

    @Test
    @DisplayName("Should handle input validation")
    void testInputValidation() {
        // Null token
        assertThatThrownBy(() -> EnhancedSaltedTokenHash.generateFor(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Token cannot be null or empty");
        
        // Empty token
        assertThatThrownBy(() -> EnhancedSaltedTokenHash.generateFor(""))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Token cannot be null or empty");
        
        // Null hash or salt in fromExisting
        assertThatThrownBy(() -> EnhancedSaltedTokenHash.fromExisting(null, "salt"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Hash and salt cannot be null");
            
        assertThatThrownBy(() -> EnhancedSaltedTokenHash.fromExisting("hash", null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Hash and salt cannot be null");
    }

    @Test
    @DisplayName("Should produce different hashes for different tokens")
    void testHashUniqueness() {
        EnhancedSaltedTokenHash hash1 = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN);
        EnhancedSaltedTokenHash hash2 = EnhancedSaltedTokenHash.generateFor(DIFFERENT_TOKEN);
        
        assertThat(hash1.hash()).isNotEqualTo(hash2.hash());
        assertThat(hash1.salt()).isNotEqualTo(hash2.salt());
        
        assertThat(hash1.verify(TEST_TOKEN)).isTrue();
        assertThat(hash1.verify(DIFFERENT_TOKEN)).isFalse();
        assertThat(hash2.verify(DIFFERENT_TOKEN)).isTrue();
        assertThat(hash2.verify(TEST_TOKEN)).isFalse();
    }

    @Test
    @DisplayName("Should produce different hashes for same token")
    void testSaltRandomness() {
        EnhancedSaltedTokenHash hash1 = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN);
        EnhancedSaltedTokenHash hash2 = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN);
        
        // Same token but different salts should produce different hashes
        assertThat(hash1.hash()).isNotEqualTo(hash2.hash());
        assertThat(hash1.salt()).isNotEqualTo(hash2.salt());
        
        // Both should verify the same token
        assertThat(hash1.verify(TEST_TOKEN)).isTrue();
        assertThat(hash2.verify(TEST_TOKEN)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "simple-token",
        "token-with-special-chars!@#$%^&*()",
        "very-long-token-" + "a".repeat(1000),
        "unicode-token-测试🔐",
        "token with spaces",
        "TOKEN-WITH-CAPS"
    })
    @DisplayName("Should handle various token formats")
    void testVariousTokenFormats(String token) {
        EnhancedSaltedTokenHash hash = EnhancedSaltedTokenHash.generateFor(token);
        
        assertThat(hash.verify(token)).isTrue();
        assertThat(hash.verify(token + "modified")).isFalse();
    }

    @Test
    @DisplayName("Should maintain backward compatibility with legacy hashes")
    void testBackwardCompatibility() {
        // Create a V1 hash (legacy format)
        EnhancedSaltedTokenHash legacyHash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V1);
        
        // Should still verify correctly
        assertThat(legacyHash.verify(TEST_TOKEN)).isTrue();
        assertThat(legacyHash.verify(DIFFERENT_TOKEN)).isFalse();
        
        // Should be detected as V1 when recreated from existing
        EnhancedSaltedTokenHash recreated = EnhancedSaltedTokenHash.fromExisting(
            legacyHash.hash(), legacyHash.salt());
        assertThat(recreated.version()).isEqualTo(Version.V1);
        assertThat(recreated.verify(TEST_TOKEN)).isTrue();
    }

    @Test
    @DisplayName("Should handle toString method")
    void testToString() {
        EnhancedSaltedTokenHash hash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN, Version.V2);
        String toString = hash.toString();
        
        assertThat(toString).contains("EnhancedSaltedTokenHash");
        assertThat(toString).contains("version=V2");
        assertThat(toString).contains("strengthLevel=2");
        assertThat(toString).doesNotContain(hash.hash()); // Should not expose sensitive data
        assertThat(toString).doesNotContain(hash.salt()); // Should not expose sensitive data
    }

    @Test
    @DisplayName("Should handle verification edge cases gracefully")
    void testVerificationEdgeCases() {
        EnhancedSaltedTokenHash hash = EnhancedSaltedTokenHash.generateFor(TEST_TOKEN);
        
        // These should all return false without throwing exceptions
        assertThat(hash.verify(null)).isFalse();
        assertThat(hash.verify("")).isFalse();
        assertThat(hash.verifyConstantTime(null)).isFalse();
        assertThat(hash.verifyConstantTime("")).isFalse();
    }
}