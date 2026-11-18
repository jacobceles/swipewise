package com.appsoflife.swipewise

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/// Dev-only, user-selected document. No storage permission or cloud account needed.
/// Keep provider I/O off receivers/main thread; failure must not affect arrivals.
object FieldLogFile {
    private const val PREFS = "swipewise_field_log"
    private const val TREE = "tree"
    // Use the extension matching text/plain; DocumentsUI otherwise adds .txt.
    private const val NAME = "walkin.txt"
    private val writer = Executors.newSingleThreadExecutor()

    private fun enabled(context: Context) =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    fun hasFolder(context: Context): Boolean {
        if (!enabled(context)) return true // Never prompt in a store build.
        val tree = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TREE, null)
            ?: return false
        return context.contentResolver.persistedUriPermissions.any {
            it.uri.toString() == tree && it.isReadPermission && it.isWritePermission
        }
    }

    fun useFolder(context: Context, tree: Uri) {
        if (!enabled(context)) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(TREE, tree.toString()).commit()
        startSession(context)
    }

    fun startSession(context: Context) {
        if (!enabled(context)) return
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)
        val at = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date())
        append(context, "\n=== SwipeWiseDev ${info.versionName}+$code $at (${TimeZone.getDefault().id}) ===\n")
    }

    fun append(context: Context, line: String) {
        if (!enabled(context)) return
        val app = context.applicationContext
        val tree = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TREE, null)
            ?.let(Uri::parse) ?: return
        writer.execute {
            try {
                val resolver = app.contentResolver
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree),
                )
                var target: Uri? = null
                val columns = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                )
                val rows = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    resolver.query(children, columns, null as Bundle?, null)
                } else {
                    resolver.query(children, columns, null, null, null)
                }
                rows?.use { cursor ->
                    while (cursor.moveToNext()) {
                        if (cursor.getString(1) == NAME) {
                            target = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                            break
                        }
                    }
                }
                val document = target ?: DocumentsContract.createDocument(
                    resolver,
                    DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
                    "text/plain", NAME,
                ) ?: return@execute
                // Append, never truncate or rotate the file the owner shares.
                resolver.openOutputStream(document, "wa")?.use {
                    it.write(line.toByteArray(Charsets.UTF_8))
                }
            } catch (error: Exception) {
                Log.w("SW.walkin", "Shared field log unavailable; private diagnostic buffer retained", error)
            }
        }
    }

    internal fun awaitWrites() {
        writer.submit {}.get()
    }
}
