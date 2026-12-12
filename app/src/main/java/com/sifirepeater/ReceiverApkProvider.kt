package com.sifirepeater

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * Shares the receiver APK bundled in the phone app's assets. Bluetooth and
 * other share targets need a content:// URI on modern Android, so the app
 * extracts the asset into its cache and serves it through this provider.
 */
class ReceiverApkProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = File(requireNotNull(context).cacheDir, APK_NAME)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = APK_MIME_TYPE

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val APK_NAME = "sifi-receiver-debug.apk"
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        /** Public install page served by GitHub Pages. */
        const val PUBLIC_PAGE_URL = "https://michaelyessian8-web.github.io/sifi/"

        /** Stable direct link to the newest CI-built receiver APK. */
        const val PUBLIC_APK_URL =
            "https://github.com/michaelyessian8-web/sifi/releases/latest/download/" +
                APK_NAME

        fun uriFor(context: Context): Uri =
            Uri.parse("content://${context.packageName}.apk/$APK_NAME")
    }
}
