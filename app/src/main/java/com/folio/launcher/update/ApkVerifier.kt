package com.folio.launcher.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * Reads what rule 5 compares: the download's sha256, the archive's package/versions/signers, and
 * the installed Opagent's own. Every call is wrapped: an unreadable file or archive is facts the
 * verifier can't give (null), which the caller treats as "that download didn't check out".
 */
internal class ApkVerifier(context: Context) {
    private val app = context.applicationContext ?: context
    private val packageManager: PackageManager = app.packageManager

    /** Lower-case hex sha256 of [file], or null when it can't be read. */
    fun sha256(file: File): String? = try {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    } catch (e: Exception) {
        null
    }

    /** The archive's manifest and certificates; null when Android can't parse it. */
    fun archiveFacts(file: File): ArchiveFacts? = try {
        val info = archiveInfo(file)
        info?.let {
            ArchiveFacts(
                packageName = it.packageName.orEmpty(),
                versionCode = it.longVersionCode.toInt(),
                versionName = it.versionName.orEmpty(),
                signerHashes = signers(it),
            )
        }
    } catch (e: Exception) {
        null
    }

    /** The installed Opagent, as the system has it (the running build is this same app). */
    fun installedFacts(): InstalledFacts? = try {
        val info = packageInfo(app.packageName)
        info?.let {
            InstalledFacts(
                packageName = it.packageName.orEmpty(),
                versionCode = it.longVersionCode.toInt(),
                signerHashes = signers(it),
            )
        }
    } catch (e: Exception) {
        null
    }

    private fun archiveInfo(file: File): PackageInfo? =
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        }

    private fun packageInfo(name: String): PackageInfo? =
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(
                name,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES)
        }

    /**
     * sha256 of each signing certificate, as hex: the same key must have signed both APKs. Both
     * reads ask for GET_SIGNING_CERTIFICATES ([archiveInfo], [packageInfo]) and compare
     * `apkContentsSigners` — the certificates that signed the APK itself. On a rotated lineage that
     * is still the newest key on both sides, so equality holds; the older history is not accepted.
     * No readable signingInfo gives an empty set, which [UpdateRules.verify] refuses.
     */
    private fun signers(info: PackageInfo): Set<String> {
        val signing = info.signingInfo ?: return emptySet()
        return signing.apkContentsSigners.orEmpty().mapNotNull { signature ->
            try {
                val digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                digest.joinToString("") { byte -> "%02x".format(byte) }
            } catch (e: Exception) {
                null
            }
        }.toSet()
    }
}
