package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 25, 34])
class FieldLogFileTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var directory: File
    private var originalFlags = 0
    private val tree = DocumentsContract.buildTreeDocumentUri("field.test", "folder")

    @Before fun setUp() {
        originalFlags = context.applicationInfo.flags
        context.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_DEBUGGABLE
        context.getSharedPreferences("swipewise_field_log", Context.MODE_PRIVATE).edit().clear().commit()
        directory = File(context.cacheDir, "shared-log-test").apply { mkdirs() }
        val provider = LogDocuments(directory)
        provider.attachInfo(context, ProviderInfo().apply {
            authority = "field.test"
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = "android.permission.MANAGE_DOCUMENTS"
        })
        ShadowContentResolver.registerProviderInternal("field.test", provider)
        // Robolectric's resolver stubs output streams instead of delegating
        // to DocumentsProvider. Supply actual append storage for these unit tests;
        // the on-device check verifies Android's "wa" mode and Files visibility.
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            DocumentsContract.buildDocumentUriUsingTree(tree, "walkin.txt"),
        ) { FileOutputStream(File(directory, "walkin.txt"), true) }
    }

    @After fun tearDown() {
        FieldLogFile.awaitWrites()
        context.applicationInfo.flags = originalFlags
    }

    @Test fun `chosen document appends beyond private ring cap and survives reopening`() {
        FieldLogFile.useFolder(context, tree)
        val large = "field entry\n".repeat(60_000)
        FieldLogFile.append(context, large)
        FieldLogFile.startSession(context)
        FieldLogFile.append(context, "last entry\n")
        FieldLogFile.awaitWrites()
        val file = File(directory, "walkin.txt")
        assertTrue(ShadowLog.getLogs().joinToString { it.msg + ": " + it.throwable?.stackTraceToString() }, file.exists())
        val text = file.readText()
        assertTrue(text.length > 512 * 1024)
        assertTrue(text.contains(large))
        assertTrue(text.endsWith("last entry\n"))
        assertEquals(1, directory.listFiles()!!.size)
    }

    @Test fun `deleted log is recreated on the next write`() {
        FieldLogFile.useFolder(context, tree)
        FieldLogFile.awaitWrites()
        assertTrue(File(directory, "walkin.txt").delete())
        FieldLogFile.append(context, "new entry\n")
        FieldLogFile.awaitWrites()
        assertEquals("new entry\n", File(directory, "walkin.txt").readText())
    }

    @Test fun `unconfigured or nondebug builds never write shared history`() {
        FieldLogFile.append(context, "unconfigured\n")
        FieldLogFile.awaitWrites()
        assertTrue(directory.listFiles()!!.isEmpty())
        context.applicationInfo.flags = originalFlags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        FieldLogFile.useFolder(context, tree)
        FieldLogFile.startSession(context)
        FieldLogFile.append(context, "release\n")
        FieldLogFile.awaitWrites()
        assertTrue(directory.listFiles()!!.isEmpty())
        assertTrue(FieldLogFile.hasFolder(context)) // Store build never prompts.
        assertFalse(context.getSharedPreferences("swipewise_field_log", Context.MODE_PRIVATE).contains("tree"))
    }

    @Test fun `folder readiness requires a persisted write grant`() {
        assertFalse(FieldLogFile.hasFolder(context))
        FieldLogFile.useFolder(context, tree)
        assertFalse(FieldLogFile.hasFolder(context))
        context.contentResolver.takePersistableUriPermission(tree,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertTrue(FieldLogFile.hasFolder(context))
    }

    @Test fun `provider failure does not escape writer or break private logging`() {
        val provider = LogDocuments(directory, fail = true)
        provider.attachInfo(context, ProviderInfo().apply {
            authority = "field.test"
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = "android.permission.MANAGE_DOCUMENTS"
        })
        ShadowContentResolver.registerProviderInternal("field.test", provider)
        FieldLogFile.useFolder(context, tree)
        WalkinLog.w(context, "private survives")
        FieldLogFile.awaitWrites()
        assertTrue(File(context.filesDir, "walkin.log").readText().contains("private survives"))
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}

private class LogDocuments(private val directory: File, private val fail: Boolean = false) : DocumentsProvider() {
    override fun onCreate() = true
    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: emptyArray())
    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        documents(projection, if (documentId == "folder") emptyList() else listOf(File(directory, documentId)))
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        if (fail) throw SecurityException("revoked")
        return documents(projection, directory.listFiles()!!.toList())
    }
    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        // ExternalStorageProvider appends the extension matching the MIME type.
        val name = if (mimeType == "text/plain" && !displayName.endsWith(".txt")) "$displayName.txt" else displayName
        File(directory, name).createNewFile()
        return name
    }
    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(directory, documentId), ParcelFileDescriptor.parseMode(mode))

    private fun documents(projection: Array<out String>?, files: List<File>): Cursor {
        val columns = projection ?: arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        return MatrixCursor(columns).apply {
            for (file in files) addRow(columns.map {
                when (it) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> file.name
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> file.name
                    else -> null
                }
            })
        }
    }
}
