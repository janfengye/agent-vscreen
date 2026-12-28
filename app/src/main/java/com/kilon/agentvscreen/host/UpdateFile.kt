package com.kilon.agentvscreen.host

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.tr
import java.io.File

/**
 * The APK of a newer release as a download ([Downloads]): once whole and with the SHA-256 GitHub states it must also be
 * this app, not an older one, by the same signer. Then Android's own installer takes over, which asks the user again.
 */
class UpdateFile(private val r: Updates.Release) : Downloads.Item {
    override val id = idOf(r)
    override val title get() = tr(S.settings_new_version, r.version)
    override val page = "UPDATE"
    override val done get() = tr(S.download_tap_to_install)

    /**
     * GitHub's API hands the file out by its number, the release page by its name. The first leads to the file with one
     * host less that may be hard to reach.
     */
    override fun plan(ctx: Context): Downloads.Plan {
        val api = r.asset?.let { Downloads.ways(ctx, "api", it, Updates.HOSTS, "application/octet-stream") }.orEmpty()
        val page = r.apk?.let { Downloads.ways(ctx, "page", it, Updates.HOSTS) }.orEmpty()
        return Downloads.Plan((api + page).sortedBy { it.turn }, file(ctx, r.version), r.size, r.sha256)
    }

    override fun finish(ctx: Context, file: File) {
        val pm = ctx.packageManager
        judge(pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES), pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES))
            ?.let { file.delete(); throw Downloads.Refused(it) }
    }

    override fun next(ctx: Context): Intent = installer(ctx, r)

    companion object {
        private const val ID = "update-"
        fun idOf(r: Updates.Release) = "$ID${r.version}"

        private fun dir(ctx: Context) = File(ctx.cacheDir, "update")
        private fun file(ctx: Context, version: String) = File(dir(ctx), "agent-vscreen-$version.apk")

        internal fun files(ctx: Context): List<File> = dir(ctx).listFiles()?.filter { it.isFile }.orEmpty()

        internal fun loading(r: Updates.Release) = Downloads.states.value[idOf(r)]?.running == true

        /** [r] is the version to get (null: none is): what was loaded of others goes, and with it the offer to install it. */
        internal fun keepOnly(ctx: Context, r: Updates.Release?) {
            Downloads.states.value.keys.filter { it.startsWith(ID) && it != r?.let(::idOf) }.forEach { Downloads.cancel(it); DownloadService.forget(ctx, it) }
            val keep = r?.let { file(ctx, it.version).name }
            dir(ctx).listFiles()?.forEach { f -> if (f.name.removeSuffix(".part") != keep) quiet("update-sweep") { f.delete() } }
        }

        internal fun judge(theirs: PackageInfo?, ours: PackageInfo): String? = when {
            theirs == null || theirs.packageName != ours.packageName || theirs.longVersionCode < ours.longVersionCode -> tr(S.update_bad_file)
            signers(theirs).let { it.isEmpty() || it != signers(ours) } -> tr(S.update_other_signer)
            else -> null
        }

        private fun signers(p: PackageInfo): Set<String> = p.signingInfo?.apkContentsSigners.orEmpty().map { it.toCharsString() }.toSet()

        /** Android's installer takes over: it asks the user, and for the right to install the first time. */
        fun installer(ctx: Context, r: Updates.Release): Intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file(ctx, r.version)), "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
