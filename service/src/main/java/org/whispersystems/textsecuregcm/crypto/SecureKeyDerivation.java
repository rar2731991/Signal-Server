/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.crypto;

import com.google.common.annotations.VisibleForTesting;
import org.signal.libsignal.protocol.kdf.HKDF;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * Enhanced cryptographic key derivation utility that provides:
 * - Standardized HKDF-based key derivation with versioning
 * - Side-channel resistant operations
 * - Cryptographic agility for algorithm migration
 * - Secure random generation with proper entropy
 */
public final class SecureKeyDerivation {

    /**
     * Supported key derivation versions for cryptographic agility
     */
    public enum Version {
        V1(1, "HKDF-SHA256", 32),
        V2(2, "HKDF-SHA384", 48),
        V3(3, "HKDF-SHA512", 64);

        private final int versionNumber;
        private final String algorithm;
        private final int defaultOutputLength;

        Version(int versionNumber, String algorithm, int defaultOutputLength) {
            this.versionNumber = versionNumber;
            this.algorithm = algorithm;
            this.defaultOutputLength = defaultOutputLength;
        }

        public int getVersionNumber() { return versionNumber; }
        public String getAlgorithm() { return algorithm; }
        public int getDefaultOutputLength() { return defaultOutputLength; }
    }

    public static final Version CURRENT_VERSION = Version.V2;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final HexFormat HEX_FORMAT = HexFormat.of();

    // Standard info strings for different use cases
    public static final String AUTH_TOKEN_INFO = "signal-auth-token-v2";
    public static final String SESSION_KEY_INFO = "signal-session-key-v2";
    public static final String BACKUP_KEY_INFO = "signal-backup-key-v2";
    public static final String MEDIA_KEY_INFO = "signal-media-key-v2";
    public static final String DEVICE_KEY_INFO = "signal-device-key-v2";

    private static final int DEFAULT_SALT_SIZE = 32; // 256 bits
    private static final int MIN_KEY_LENGTH = 16;    // 128 bits minimum
    private static final int MAX_KEY_LENGTH = 64;    // 512 bits maximum

    /**
     * Represents a derived key with its metadata
     */
    public static final class DerivedKey {
        private final byte[] keyMaterial;
        private final String salt;
        private final Version version;
        private final String info;

        private DerivedKey(byte[] keyMaterial, String salt, Version version, String info) {
            this.keyMaterial = Arrays.copyOf(keyMaterial, keyMaterial.length);
            this.salt = salt;
            this.version = version;
            this.info = info;
        }

        public byte[] getKeyMaterial() {
            return Arrays.copyOf(keyMaterial, keyMaterial.length);
        }

        public String getSalt() { return salt; }
        public Version getVersion() { return version; }
        public String getInfo() { return info; }

        /**
         * Securely clear the key material from memory
         */
        public void clear() {
            Arrays.fill(keyMaterial, (byte) 0);
        }

        /**
         * Constant-time comparison with another derived key
         */
        public boolean constantTimeEquals(DerivedKey other) {
            if (other == null || this.keyMaterial.length != other.keyMaterial.length) {
                return false;
            }
            return MessageDigest.isEqual(this.keyMaterial, other.keyMaterial);
        }
    }

    /**
     * Generate a cryptographically secure random salt
     */
    public static String generateSalt() {
        return generateSalt(DEFAULT_SALT_SIZE);
    }

    /**
     * Generate a cryptographically secure random salt of specified size
     */
    public static String generateSalt(int sizeBytes) {
        if (sizeBytes < 16 || sizeBytes > 64) {
            throw new IllegalArgumentException("Salt size must be between 16 and 64 bytes");
        }
        
        byte[] salt = new byte[sizeBytes];
        SECURE_RANDOM.nextBytes(salt);
        return HEX_FORMAT.formatHex(salt);
    }

    /**
     * Derive a key using the current version and standard parameters
     */
    public static DerivedKey deriveKey(String inputKeyMaterial, String info) {
        return deriveKey(inputKeyMaterial, generateSalt(), info, CURRENT_VERSION);
    }

    /**
     * Derive a key with specified salt and version
     */
    public static DerivedKey deriveKey(String inputKeyMaterial, String salt, String info, Version version) {
        return deriveKey(inputKeyMaterial, salt, info, version, version.getDefaultOutputLength());
    }

    /**
     * Derive a key with full parameter control
     */
    public static DerivedKey deriveKey(String inputKeyMaterial, String salt, String info, 
                                     Version version, int outputLength) {
        if (inputKeyMaterial == null || inputKeyMaterial.isEmpty()) {
            throw new IllegalArgumentException("Input key material cannot be null or empty");
        }
        if (salt == null || salt.isEmpty()) {
            throw new IllegalArgumentException("Salt cannot be null or empty");
        }
        if (info == null || info.isEmpty()) {
            throw new IllegalArgumentException("Info string cannot be null or empty");
        }
        if (outputLength < MIN_KEY_LENGTH || outputLength > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("Output length must be between " + MIN_KEY_LENGTH + 
                                             " and " + MAX_KEY_LENGTH + " bytes");
        }

        byte[] ikm = inputKeyMaterial.getBytes(StandardCharsets.UTF_8);
        byte[] saltBytes = HEX_FORMAT.parseHex(salt);
        byte[] infoBytes = createVersionedInfo(info, version);

        byte[] derivedKey = switch (version) {
            case V1 -> HKDF.deriveSecrets(ikm, saltBytes, infoBytes, outputLength);
            case V2 -> deriveHKDFSHA384(ikm, saltBytes, infoBytes, outputLength);
            case V3 -> deriveHKDFSHA512(ikm, saltBytes, infoBytes, outputLength);
        };

        return new DerivedKey(derivedKey, salt, version, info);
    }

    /**
     * Verify a key against expected derived key material
     */
    public static boolean verifyKey(String inputKeyMaterial, String salt, String info, 
                                  Version version, byte[] expectedKey) {
        if (expectedKey == null) {
            return false;
        }

        try {
            DerivedKey derived = deriveKey(inputKeyMaterial, salt, info, version, expectedKey.length);
            boolean result = MessageDigest.isEqual(derived.getKeyMaterial(), expectedKey);
            derived.clear(); // Clean up derived key
            return result;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Create multiple derived keys from the same input material for different purposes
     */
    public static DerivedKey[] deriveMultipleKeys(String inputKeyMaterial, String salt, 
                                                String[] infoStrings, Version version) {
        if (infoStrings == null || infoStrings.length == 0) {
            throw new IllegalArgumentException("Info strings array cannot be null or empty");
        }

        DerivedKey[] keys = new DerivedKey[infoStrings.length];
        for (int i = 0; i < infoStrings.length; i++) {
            keys[i] = deriveKey(inputKeyMaterial, salt, infoStrings[i], version);
        }
        return keys;
    }

    /**
     * Constant-time string comparison for security-sensitive operations
     */
    public static boolean constantTimeStringEquals(String a, String b) {
        if (a == null || b == null) {
            return a == b;
        }
        
        byte[] aBytes = a.getBytes(StandardCharsets.UTF_8);
        byte[] bBytes = b.getBytes(StandardCharsets.UTF_8);
        
        return MessageDigest.isEqual(aBytes, bBytes);
    }

    /**
     * Constant-time hex string comparison
     */
    public static boolean constantTimeHexEquals(String hexA, String hexB) {
        if (hexA == null || hexB == null) {
            return hexA == hexB;
        }

        try {
            byte[] aBytes = HEX_FORMAT.parseHex(hexA);
            byte[] bBytes = HEX_FORMAT.parseHex(hexB);
            return MessageDigest.isEqual(aBytes, bBytes);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Create a versioned info string to ensure forward compatibility
     */
    @VisibleForTesting
    static byte[] createVersionedInfo(String baseInfo, Version version) {
        String versionedInfo = baseInfo + "-v" + version.getVersionNumber();
        return versionedInfo.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * HKDF with SHA-384 (for Version V2)
     */
    private static byte[] deriveHKDFSHA384(byte[] ikm, byte[] salt, byte[] info, int length) {
        try {
            // Extract phase
            Mac hmac = Mac.getInstance("HmacSHA384");
            hmac.init(new SecretKeySpec(salt, "HmacSHA384"));
            byte[] prk = hmac.doFinal(ikm);

            // Expand phase
            hmac.init(new SecretKeySpec(prk, "HmacSHA384"));
            byte[] result = new byte[length];
            int hashLen = 48; // SHA-384 output length
            int n = (length + hashLen - 1) / hashLen;
            
            byte[] t = new byte[0];
            int pos = 0;
            
            for (int i = 1; i <= n; i++) {
                hmac.reset();
                hmac.update(t);
                hmac.update(info);
                hmac.update((byte) i);
                t = hmac.doFinal();
                
                int copyLen = Math.min(hashLen, length - pos);
                System.arraycopy(t, 0, result, pos, copyLen);
                pos += copyLen;
            }
            
            return result;
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new RuntimeException("HKDF-SHA384 derivation failed", e);
        }
    }

    /**
     * HKDF with SHA-512 (for Version V3)
     */
    private static byte[] deriveHKDFSHA512(byte[] ikm, byte[] salt, byte[] info, int length) {
        try {
            // Extract phase
            Mac hmac = Mac.getInstance("HmacSHA512");
            hmac.init(new SecretKeySpec(salt, "HmacSHA512"));
            byte[] prk = hmac.doFinal(ikm);

            // Expand phase
            hmac.init(new SecretKeySpec(prk, "HmacSHA512"));
            byte[] result = new byte[length];
            int hashLen = 64; // SHA-512 output length
            int n = (length + hashLen - 1) / hashLen;
            
            byte[] t = new byte[0];
            int pos = 0;
            
            for (int i = 1; i <= n; i++) {
                hmac.reset();
                hmac.update(t);
                hmac.update(info);
                hmac.update((byte) i);
                t = hmac.doFinal();
                
                int copyLen = Math.min(hashLen, length - pos);
                System.arraycopy(t, 0, result, pos, copyLen);
                pos += copyLen;
            }
            
            return result;
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new RuntimeException("HKDF-SHA512 derivation failed", e);
        }
    }

    private SecureKeyDerivation() {
        // Utility class - prevent instantiation
    }
}