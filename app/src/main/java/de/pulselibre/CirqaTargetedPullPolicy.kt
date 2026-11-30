package de.pulselibre

import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/**
 * Conservative file-identity policy. A listed file is skipped only when its
 * identity matches an earlier successful import and the verified local
 * original with the recorded SHA-256 is still present. Otherwise it is pulled
 * again.
 */
object CirqaTargetedPullPolicy {
    data class ItemIdentity(
        val uidKey: String,
        val dataTypeKey: String,
        val dataSize: Long,
        val flags: Long,
        /** Per-file transaction identifier, when available. */
        val transactionId: Long? = null
    )

    data class CompletedImport(
        val identity: ItemIdentity,
        val contentSha256: String,
        val importSucceeded: Boolean,
        val uidStabilityEvidence: CirqaUidStabilityEvidence?,
        /** The verified original with [contentSha256] is still stored locally (checked by the caller). */
        val localCopyVerified: Boolean = false
    )

    private val SHA256 = Regex("[0-9a-f]{64}")

    fun shouldPull(
        identity: ItemIdentity,
        completedImports: Collection<CompletedImport>
    ): Boolean {
        if (identity.uidKey.isEmpty() || identity.dataTypeKey.isEmpty() || identity.dataSize <= 0L) return true
        if (identity.transactionId == null) return true
        return completedImports.none {
            it.identity == identity && it.importSucceeded && it.contentSha256.matches(SHA256) && it.localCopyVerified
        }
    }

    /**
     * A content-addressed filename and matching length do not prove the bytes
     * stayed intact after the original import. Fail closed unless the regular
     * file itself still hashes to the manifest SHA.
     */
    fun localCopyMatches(file: java.io.File, expectedSize: Long, expectedSha256: String): Boolean {
        if (expectedSize !in 1..CirqaVerifiedRawFileStore.MAX_FILE_BYTES ||
            !expectedSha256.matches(SHA256)
        ) return false
        return try {
            val path = file.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(path) || file.length() != expectedSize
            ) return false
            val digest = MessageDigest.getInstance("SHA-256")
            var bytesRead = 0L
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytesRead += count
                    if (bytesRead > expectedSize) return false
                    digest.update(buffer, 0, count)
                }
            }
            bytesRead == expectedSize && digest.digest().lowerHex() == expectedSha256
        } catch (_: Exception) {
            false
        }
    }

    fun stabilityKey(identity: ItemIdentity): String =
        MessageDigest.getInstance("SHA-256")
            .digest(
                ("${identity.uidKey}:${identity.dataTypeKey}:${identity.dataSize}:${identity.flags}" +
                    (identity.transactionId?.let { ":tr=$it" } ?: ""))
                    .toByteArray()
            )
            .lowerHex()
}
