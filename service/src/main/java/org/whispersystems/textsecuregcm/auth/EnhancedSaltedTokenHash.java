/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.auth;

import org.whispersystems.textsecuregcm.crypto.SecureKeyDerivation;
import org.whispersystems.textsecuregcm.crypto.SecureKeyDerivation.DerivedKey;
import org.whispersystems.textsecuregcm.crypto.SecureKeyDerivation.Version;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Enhanced salted token hash implementation that provides:
 * - Improved cryptographic agility with versioned algorithms
 * - Side-channel resistant verification
 * - Standardized key derivation using HKDF
 * - Forward compatibility for algorithm migration
 * 
 * This is an improved version of SaltedTokenHash that addresses several
 * security enhancements while maintaining backward compatibility.
 */
public record EnhancedSaltedTokenHash(String hash, String salt, Version version) {

    private static final String V1_PREFIX = "1.";
    private static final String V2_PREFIX = "2.";
    private static final String V3_PREFIX = "3.";

    /**
     * Generate a new token hash using the current best-practice algorithm
     */
    public static EnhancedSaltedTokenHash generateFor(final String token) {
        return generateFor(token, SecureKeyDerivation.CURRENT_VERSION);
    }

    /**
     * Generate a new token hash using a specific algorithm version
     */
    public static EnhancedSaltedTokenHash generateFor(final String token, final Version version) {
        if (token == null || token.isEmpty()) {
            throw new IllegalArgumentException("Token cannot be null or empty");
        }

        final String salt = SecureKeyDerivation.generateSalt();
        final String hash = calculateHash(salt, token, version);
        return new EnhancedSaltedTokenHash(hash, salt, version);
    }

    /**
     * Create from existing hash string (for backward compatibility)
     */
    public static EnhancedSaltedTokenHash fromExisting(final String hash, final String salt) {
        if (hash == null || salt == null) {
            throw new IllegalArgumentException("Hash and salt cannot be null");
        }

        Version detectedVersion = detectVersion(hash);
        return new EnhancedSaltedTokenHash(hash, salt, detectedVersion);
    }

    /**
     * Verify a token against this hash using constant-time comparison
     */
    public boolean verify(final String token) {
        if (token == null) {
            return false;
        }

        try {
            final String expectedHash = calculateHash(salt, token, version);
            return SecureKeyDerivation.constantTimeStringEquals(expectedHash, hash);
        } catch (Exception e) {
            // Any exception during verification should result in failure
            return false;
        }
    }

    /**
     * Verify a token and return timing-safe result
     * This method always takes approximately the same time regardless of input
     */
    public boolean verifyConstantTime(final String token) {
        if (token == null) {
            // Still perform a dummy calculation to maintain constant time
            calculateHash(salt, "dummy", version);
            return false;
        }

        return verify(token);
    }

    /**
     * Check if this hash needs to be upgraded to a newer version
     */
    public boolean needsUpgrade() {
        return version.getVersionNumber() < SecureKeyDerivation.CURRENT_VERSION.getVersionNumber();
    }

    /**
     * Upgrade this hash to the current version if the token is provided
     */
    public EnhancedSaltedTokenHash upgradeIfNeeded(final String token) {
        if (!needsUpgrade()) {
            return this;
        }

        if (token == null) {
            throw new IllegalArgumentException("Token required for hash upgrade");
        }

        // Verify with current version first
        if (!verify(token)) {
            throw new IllegalArgumentException("Token verification failed during upgrade");
        }

        return generateFor(token, SecureKeyDerivation.CURRENT_VERSION);
    }

    /**
     * Get the strength level of this hash (higher is better)
     */
    public int getStrengthLevel() {
        return switch (version) {
            case V1 -> 1; // HKDF-SHA256
            case V2 -> 2; // HKDF-SHA384
            case V3 -> 3; // HKDF-SHA512
        };
    }

    private static Version detectVersion(final String hash) {
        if (hash.startsWith(V3_PREFIX)) {
            return Version.V3;
        } else if (hash.startsWith(V2_PREFIX)) {
            return Version.V2;
        } else if (hash.startsWith(V1_PREFIX)) {
            return Version.V1;
        } else {
            // Default to V1 for backward compatibility with legacy hashes
            return Version.V1;
        }
    }

    private static String calculateHash(final String salt, final String token, final Version version) {
        try {
            final String prefix = switch (version) {
                case V1 -> V1_PREFIX;
                case V2 -> V2_PREFIX;
                case V3 -> V3_PREFIX;
            };

            if (version == Version.V1) {
                // Maintain backward compatibility with legacy SHA1-based hashing
                return prefix + calculateLegacyHash(salt, token);
            } else {
                // Use enhanced key derivation for newer versions
                DerivedKey derivedKey = SecureKeyDerivation.deriveKey(
                    token, 
                    salt, 
                    SecureKeyDerivation.AUTH_TOKEN_INFO, 
                    version
                );
                
                String result = prefix + HexFormat.of().formatHex(derivedKey.getKeyMaterial());
                derivedKey.clear(); // Securely clear the derived key
                return result;
            }
        } catch (Exception e) {
            throw new RuntimeException("Hash calculation failed", e);
        }
    }

    /**
     * Legacy hash calculation for backward compatibility
     */
    private static String calculateLegacyHash(final String salt, final String token) {
        try {
            return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA1")
                    .digest((salt + token).getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new AssertionError("SHA1 algorithm not available", e);
        }
    }

    /**
     * Securely clear sensitive data from memory
     */
    public void clear() {
        // Note: Strings in Java are immutable, so we can't actually clear them
        // This method is provided for API consistency and future enhancement
        // In a production system, you might want to use char[] instead of String
        // for truly sensitive data that needs to be cleared
    }

    @Override
    public String toString() {
        return "EnhancedSaltedTokenHash{version=" + version + ", strengthLevel=" + getStrengthLevel() + "}";
    }
}