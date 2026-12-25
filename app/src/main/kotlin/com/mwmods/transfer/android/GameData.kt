// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.mwmods.transfer.core.DataAccess
import com.mwmods.transfer.core.DataAccessPolicy
import com.mwmods.transfer.core.FileSink
import com.mwmods.transfer.core.FileSource
import com.mwmods.transfer.core.GroupKind
import com.mwmods.transfer.core.JavaFileSource
import com.mwmods.transfer.core.Meta
import com.mwmods.transfer.core.Protocol
import com.mwmods.transfer.core.SendGroup
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/*
 * Android/data/<pkg> and Android/obb/<pkg> of OTHER apps:
 *   Android 10 and below : plain java.io.File with the storage permission.
 *   Android 11 and 12    : only through a per-app folder grant (Storage Access Framework). The user picks
 *                          the folder once; the app is remembered. The folder must already exist, which
 *                          means the app has to be installed first.
 *   Android 13+          : Android/data is blocked for every app. OBB works only for an app the user allowed to
 *                          "install unknown apps" (see InstallerObb.kt): plain files, and the app need not be installed.
 * Which of these applies is decided in one place: core/DataAccessPolicy.kt.
 */

enum class DataArea(val dirName: String, val kind: GroupKind, private val ar: String, private val en: String) {
    OBB("obb", GroupKind.OBB, "OBB", "OBB"),
    DATA("data", GroupKind.APP_DATA, "بيانات", "Data");

    val label: String get() = tr(ar, en)

    companion object {
        fun of(kind: GroupKind): DataArea? = values().firstOrNull { it.kind == kind }
    }
}

object SafAccess {
    private const val AUTHORITY = "com.android.externalstorage.documents"

    /** True where a folder grant is the way in (Android 11 and 12). */
    fun isSafMode(): Boolean = Build.VERSION.SDK_INT in 30..32

    private fun expectedId(area: DataArea, pkg: String) = "primary:Android/${area.dirName}/$pkg"

    private fun treeIdOrNull(uri: Uri): String? = try {
        DocumentsContract.getTreeDocumentId(uri)
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Opens the system folder picker already pointing at the app's folder. */
    fun grantIntent(area: DataArea, pkg: String): Intent {
        val initial = DocumentsContract.buildDocumentUri(AUTHORITY, expectedId(area, pkg))
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
    }

    /** Keeps the grant, but only if the user really picked THAT app's folder (nothing broader). */
    fun persist(context: Context, area: DataArea, pkg: String, picked: Uri): Boolean {
        if (!Protocol.isValidPackageName(pkg)) return false
        if (treeIdOrNull(picked) != expectedId(area, pkg)) return false
        return try {
            context.contentResolver.takePersistableUriPermission(
                picked,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            true
        } catch (e: SecurityException) {
            false
        }
    }

    fun grantedTree(context: Context, area: DataArea, pkg: String): Uri? {
        if (!Protocol.isValidPackageName(pkg)) return null
        val expected = expectedId(area, pkg)
        return context.contentResolver.persistedUriPermissions.firstOrNull {
            it.isReadPermission && it.isWritePermission && treeIdOrNull(it.uri) == expected
        }?.uri
    }
}

/** Writes into a granted folder. Existing files are replaced. */
class SafFileSink(private val context: Context, treeUri: Uri) : FileSink {
    private val root: DocumentFile? = DocumentFile.fromTreeUri(context, treeUri)
    private val created = HashMap<String, DocumentFile>()

    override fun open(relPath: String): OutputStream {
        var dir = root ?: throw IOException("Folder is no longer accessible")
        val parts = relPath.split('/')
        for (i in 0 until parts.size - 1) {
            val existing = dir.findFile(parts[i])
            dir = if (existing != null && existing.isDirectory) {
                existing
            } else {
                dir.createDirectory(parts[i]) ?: throw IOException("Cannot create folder ${parts[i]}")
            }
        }
        val name = parts.last()
        dir.findFile(name)?.delete()
        val file = dir.createFile("application/octet-stream", name) ?: throw IOException("Cannot create $relPath")
        // some providers append an extension for the mime type: put the exact name back
        if (file.name != name) file.renameTo(name)
        created[relPath] = file
        return context.contentResolver.openOutputStream(file.uri, "w") ?: throw IOException("Cannot write $relPath")
    }

    override fun discard(relPath: String) {
        created.remove(relPath)?.let { runCatching { it.delete() } }
    }
}

class DocumentFileSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val relPath: String,
    override val size: Long
) : FileSource {
    override fun open(): InputStream = resolver.openInputStream(uri) ?: throw IOException("Cannot open $relPath")
}

object GameData {
    /** How [area] is reached on this Android (the table is in core/DataAccessPolicy.kt). */
    fun accessFor(area: DataArea): DataAccess = DataAccessPolicy.accessFor(Build.VERSION.SDK_INT, area.kind)

    fun supported(area: DataArea): Boolean = accessFor(area) != DataAccess.NONE

    /** Is there any game folder at all that this Android can send or receive? */
    fun supportedAny(): Boolean = DataArea.values().any { supported(it) }

    @Suppress("DEPRECATION")
    private fun directDir(area: DataArea, pkg: String) =
        File(Environment.getExternalStorageDirectory(), "Android/${area.dirName}/$pkg")

    // an app's cache is useless on another phone and can be huge
    private fun isSkipped(area: DataArea, rel: String) =
        rel == InstallerObb.PROBE_NAME ||
            (area == DataArea.DATA && (rel.startsWith("cache/") || rel.startsWith("code_cache/")))

    private fun topLevelSkipped(area: DataArea, name: String?) =
        name == InstallerObb.PROBE_NAME || (area == DataArea.DATA && (name == "cache" || name == "code_cache"))

    /** Is there something to send? true/false, or null when we cannot know without a folder grant or a permission. */
    fun hasContent(context: Context, area: DataArea, pkg: String): Boolean? {
        if (!Protocol.isValidPackageName(pkg)) return false
        return when (accessFor(area)) {
            DataAccess.NONE -> false
            DataAccess.DIRECT -> directDir(area, pkg).list()?.toList().orEmpty().any { !topLevelSkipped(area, it) }
            DataAccess.INSTALLER -> installerHasContent(context, pkg)
            DataAccess.FOLDER_GRANT -> {
                val tree = SafAccess.grantedTree(context, area, pkg) ?: return null
                val root = DocumentFile.fromTreeUri(context, tree) ?: return false
                root.listFiles().any { !topLevelSkipped(area, it.name) }
            }
        }
    }

    /**
     * Android 13+ OBB. Without the "install unknown apps" permission nothing can be known (null: the checkbox is
     * shown and ticking it asks for the permission). With it, a folder that lists files has OBB; an empty one only
     * means "none" when the system really lets us look (a test file proves it), otherwise it is still unknown.
     */
    private fun installerHasContent(context: Context, pkg: String): Boolean? {
        if (!InstallerObb.hasPermission(context)) return null
        val names = InstallerObb.dir(pkg).list()?.filter { it != InstallerObb.PROBE_NAME }.orEmpty()
        if (names.isNotEmpty()) return true
        return if (InstallerObb.active(context)) false else null
    }

    /** Every file of the app's folder, as sources. Slow for huge folders: call from a background thread. */
    fun sources(context: Context, area: DataArea, pkg: String): List<FileSource> {
        if (!Protocol.isValidPackageName(pkg)) return emptyList()
        return when (accessFor(area)) {
            DataAccess.NONE -> emptyList()
            DataAccess.DIRECT ->
                JavaFileSource.fromDirectory(directDir(area, pkg))
                    .filter { Protocol.isSafeRelPath(it.relPath) && !isSkipped(area, it.relPath) }
            DataAccess.INSTALLER ->
                if (InstallerObb.hasPermission(context)) {
                    JavaFileSource.fromDirectory(InstallerObb.dir(pkg))
                        .filter { Protocol.isSafeRelPath(it.relPath) && !isSkipped(area, it.relPath) }
                } else {
                    emptyList()
                }
            DataAccess.FOLDER_GRANT -> grantedSources(context, area, pkg)
        }
    }

    private fun grantedSources(context: Context, area: DataArea, pkg: String): List<FileSource> {
        val tree = SafAccess.grantedTree(context, area, pkg) ?: return emptyList()
        val root = DocumentFile.fromTreeUri(context, tree) ?: return emptyList()
        val out = ArrayList<FileSource>()

        fun walk(dir: DocumentFile, prefix: String) {
            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                val rel = prefix + name
                if (child.isDirectory) {
                    if (!(prefix.isEmpty() && topLevelSkipped(area, name))) walk(child, "$rel/")
                } else if (child.isFile && Protocol.isSafeRelPath(rel)) {
                    out.add(DocumentFileSource(context.contentResolver, child.uri, rel, child.length()))
                }
            }
        }
        walk(root, "")
        return out.sortedBy { it.relPath }
    }

    fun toSendGroup(id: Int, app: InstalledApp, area: DataArea, sources: List<FileSource>, context: Context? = null): SendGroup = SendGroup(
        id = id,
        kind = area.kind,
        title = "${app.label} — ${area.label}",
        meta = app.offerMeta(context),
        sources = sources
    )
}
