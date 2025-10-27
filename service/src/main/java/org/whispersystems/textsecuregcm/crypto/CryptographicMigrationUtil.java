/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.crypto;

import org.whispersystems.textsecuregcm.auth.EnhancedSaltedTokenHash;
import org.whispersystems.textsecuregcm.auth.SaltedTokenHash;
import org.whispersystems.textsecuregcm.crypto.SecureKeyDerivation.DerivedKey;
import org.whispersystems.textsecuregcm.crypto.SecureKeyDerivation.Version;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Utility class to help migrate existing cryptographic implementations
 * to use the enhanced SecureKeyDerivation system while maintaining
 * backward compatibility.
 * 
 * This class provides:
 * - Migration helpers for existing token hashes
 * - Batch upgrade operations
 * - Performance-optimized key derivation
 * - Integration examples with existing Signal server components
 */
public final class CryptographicMigrationUtil {

    private static final Executor CRYPTO_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * Migration result containing both old and new hash formats
     */
    public static final class MigrationResult {
        private final SaltedTokenHash legacyHash;
        private final EnhancedSaltedTokenHash enhancedHash;
        private final boolean migrationNeeded;

        private MigrationResult(SaltedTokenHash legacyHash, EnhancedSaltedTokenHash enhancedHash, boolean migrationNeeded) {
            this.legacyHash = legacyHash;
            this.enhancedHash = enhancedHash;
            this.migrationNeeded = migrationNeeded;
        }

        public SaltedTokenHash getLegacyHash() { return legacyHash; }
        public EnhancedSaltedTokenHash getEnhancedHash() { return enhancedHash; }
        public boolean isMigrationNeeded() { return migrationNeeded; }
    }

    /**
     * Migrate a legacy SaltedTokenHash to the enhanced version
     * This method verifies the token against the legacy hash before migration
     */
    public static MigrationResult migrateLegacyHash(SaltedTokenHash legacyHash, String token) {
        if (legacyHash == null || token == null) {
            throw new IllegalArgumentException("Legacy hash and token cannot be null");
        }

        // Verify token against legacy hash first
        if (!legacyHash.verify(token)) {
            throw new IllegalArgumentException("Token verification failed against legacy hash");
        }

        // Create enhanced version
        EnhancedSaltedTokenHash enhancedHash = EnhancedSaltedTokenHash.generateFor(token);
        
        return new MigrationResult(legacyHash, enhancedHash, true);
    }

    /**
     * Asynchronously migrate a legacy hash to avoid blocking operations
     */
    public static CompletableFuture<MigrationResult> migrateLegacyHashAsync(SaltedTokenHash legacyHash, String token) {
        return CompletableFuture.supplyAsync(() -> migrateLegacyHash(legacyHash, token), CRYPTO_EXECUTOR);
    }

    /**
     * Check if a legacy hash should be migrated based on version
     */
    public static boolean shouldMigrateLegacyHash(SaltedTokenHash legacyHash) {
        if (legacyHash == null) {
            return false;
        }
        
        // Legacy hashes using SHA1 (V1) should be migrated
        return legacyHash.getVersion() == SaltedTokenHash.Version.V1;
    }

    /**
     * Derive keys for multiple purposes from a single master key
     * This is useful for deriving session keys, backup keys, etc. from a user's master key
     */
    public static class MultiPurposeKeyDerivation {
        private final String masterKey;
        private final String salt;
        private final Version version;

        public MultiPurposeKeyDerivation(String masterKey, String salt, Version version) {
            this.masterKey = masterKey;
            this.salt = salt;
            this.version = version;
        }

        public MultiPurposeKeyDerivation(String masterKey) {
            this(masterKey, SecureKeyDerivation.generateSalt(), SecureKeyDerivation.CURRENT_VERSION);
        }

        /**
         * Derive a session key for message encryption
         */
        public DerivedKey deriveSessionKey() {
            return SecureKeyDerivation.deriveKey(masterKey, salt, SecureKeyDerivation.SESSION_KEY_INFO, version);
        }

        /**
         * Derive a backup encryption key
         */
        public DerivedKey deriveBackupKey() {
            return SecureKeyDerivation.deriveKey(masterKey, salt, SecureKeyDerivation.BACKUP_KEY_INFO, version);
        }

        /**
         * Derive a media encryption key
         */
        public DerivedKey deriveMediaKey() {
            return SecureKeyDerivation.deriveKey(masterKey, salt, SecureKeyDerivation.MEDIA_KEY_INFO, version);
        }

        /**
         * Derive a device-specific key
         */
        public DerivedKey deriveDeviceKey(String deviceId) {
            String deviceSpecificInfo = SecureKeyDerivation.DEVICE_KEY_INFO + "-" + deviceId;
            return SecureKeyDerivation.deriveKey(masterKey, salt, deviceSpecificInfo, version);
        }

        /**
         * Derive all keys at once for efficiency
         */
        public KeySet deriveAllKeys() {
            String[] infoStrings = {
                SecureKeyDerivation.SESSION_KEY_INFO,
                SecureKeyDerivation.BACKUP_KEY_INFO,
                SecureKeyDerivation.MEDIA_KEY_INFO
            };
            
            DerivedKey[] keys = SecureKeyDerivation.deriveMultipleKeys(masterKey, salt, infoStrings, version);
            return new KeySet(keys[0], keys[1], keys[2]);
        }

        public String getSalt() { return salt; }
        public Version getVersion() { return version; }
    }

    /**
     * Container for a complete set of derived keys
     */
    public static final class KeySet {
        private final DerivedKey sessionKey;
        private final DerivedKey backupKey;
        private final DerivedKey mediaKey;

        private KeySet(DerivedKey sessionKey, DerivedKey backupKey, DerivedKey mediaKey) {
            this.sessionKey = sessionKey;
            this.backupKey = backupKey;
            this.mediaKey = mediaKey;
        }

        public DerivedKey getSessionKey() { return sessionKey; }
        public DerivedKey getBackupKey() { return backupKey; }
        public DerivedKey getMediaKey() { return mediaKey; }

        /**
         * Securely clear all keys
         */
        public void clearAll() {
            sessionKey.clear();
            backupKey.clear();
            mediaKey.clear();
        }
    }

    /**
     * Enhanced media encryption parameters using secure key derivation
     */
    public static class EnhancedMediaEncryptionParameters {
        private final DerivedKey encryptionKey;
        private final DerivedKey macKey;

        private EnhancedMediaEncryptionParameters(DerivedKey encryptionKey, DerivedKey macKey) {
            this.encryptionKey = encryptionKey;
            this.macKey = macKey;
        }

        /**
         * Create media encryption parameters from a master key
         */
        public static EnhancedMediaEncryptionParameters fromMasterKey(String masterKey, String mediaId) {
            String salt = SecureKeyDerivation.generateSalt();
            
            // Derive encryption key
            String encryptionInfo = SecureKeyDerivation.MEDIA_KEY_INFO + "-encryption-" + mediaId;
            DerivedKey encryptionKey = SecureKeyDerivation.deriveKey(
                masterKey, salt, encryptionInfo, SecureKeyDerivation.CURRENT_VERSION, 32);
            
            // Derive MAC key
            String macInfo = SecureKeyDerivation.MEDIA_KEY_INFO + "-mac-" + mediaId;
            DerivedKey macKey = SecureKeyDerivation.deriveKey(
                masterKey, salt, macInfo, SecureKeyDerivation.CURRENT_VERSION, 32);
            
            return new EnhancedMediaEncryptionParameters(encryptionKey, macKey);
        }

        public byte[] getEncryptionKey() {
            return encryptionKey.getKeyMaterial();
        }

        public byte[] getMacKey() {
            return macKey.getKeyMaterial();
        }

        /**
         * Calculate output size including IV, ciphertext, and MAC
         */
        public int outputSize(final int inputSize) {
            // AES-256 has 16-byte block size, and always adds a block if the plaintext is a multiple of the block size
            final int numBlocks = (inputSize + 16) / 16;
            // 16-byte IV will be generated and prepended to the ciphertext
            // IV + AES-256 encrypted data + HMAC-SHA256 (32 bytes)
            return 16 + (numBlocks * 16) + 32;
        }

        /**
         * Securely clear the keys
         */
        public void clear() {
            encryptionKey.clear();
            macKey.clear();
        }
    }

    /**
     * Demonstrate integration with existing UnidentifiedAccessUtil pattern
     */
    public static class EnhancedUnidentifiedAccess {
        
        /**
         * Derive unidentified access key using secure key derivation
         */
        public static byte[] deriveUnidentifiedAccessKey(String userMasterKey, String recipientId) {
            String info = "unidentified-access-" + recipientId;
            DerivedKey key = SecureKeyDerivation.deriveKey(
                userMasterKey, 
                SecureKeyDerivation.generateSalt(), 
                info, 
                SecureKeyDerivation.CURRENT_VERSION,
                16 // 128-bit key for unidentified access
            );
            
            byte[] result = key.getKeyMaterial();
            key.clear();
            return result;
        }

        /**
         * Combine multiple access keys using secure XOR with proper key derivation
         */
        public static byte[] combineAccessKeys(String masterKey, String[] recipientIds) {
            if (recipientIds == null || recipientIds.length == 0) {
                throw new IllegalArgumentException("Recipient IDs cannot be null or empty");
            }

            String salt = SecureKeyDerivation.generateSalt();
            byte[] combined = new byte[16]; // 128-bit result
            
            for (String recipientId : recipientIds) {
                String info = "multi-recipient-access-" + recipientId;
                DerivedKey key = SecureKeyDerivation.deriveKey(masterKey, salt, info, 
                    SecureKeyDerivation.CURRENT_VERSION, 16);
                
                byte[] keyMaterial = key.getKeyMaterial();
                for (int i = 0; i < combined.length; i++) {
                    combined[i] ^= keyMaterial[i];
                }
                
                key.clear();
            }
            
            return combined;
        }
    }

    /**
     * Performance benchmarking utility for key derivation operations
     */
    public static class PerformanceBenchmark {
        
        public static void benchmarkKeyDerivation(int iterations) {
            String testInput = "benchmark-input-material";
            String testInfo = "benchmark-info";
            
            System.out.println("Benchmarking key derivation performance...");
            
            for (Version version : Version.values()) {
                long startTime = System.nanoTime();
                
                for (int i = 0; i < iterations; i++) {
                    String salt = SecureKeyDerivation.generateSalt();
                    DerivedKey key = SecureKeyDerivation.deriveKey(testInput, salt, testInfo, version);
                    key.clear();
                }
                
                long endTime = System.nanoTime();
                double avgTimeMs = (endTime - startTime) / 1_000_000.0 / iterations;
                
                System.out.printf("%s: %.3f ms per derivation%n", version, avgTimeMs);
            }
        }
    }

    private CryptographicMigrationUtil() {
        // Utility class - prevent instantiation
    }
}