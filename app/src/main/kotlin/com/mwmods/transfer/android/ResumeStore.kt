// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.mwmods.transfer.core.DoneFile
import com.mwmods.transfer.core.JavaFileSink
import com.mwmods.transfer.core.ResumeLedger
import java.io.File

/**
 * What survives a broken transfer on this phone, so the next attempt can go on from there (see core/Resume.kt):
 *
 *   done:<key>  a file that arrived complete: "<time>|<crc>|<where it was put>"   (the ledger)
 *   part:<name> the half-written file that waits in Downloads (Android 10+, where it is a hidden MediaStore row):
 *               "<time>|<uri>"                                                      (the part index)
 *
 * Entries older than [KEEP_MS] are forgotten (and their half files deleted) every time a session starts: after a day
 * nobody expects "continue" to still work, and a stale entry must never make a new transfer skip a file.
 */
internal class ResumeStore(context: Context) : ResumeLedger {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- ledger

    override fun done(key: String): DoneFile? {
        val raw = prefs.getString(DONE + key, null) ?: return null
        val parts = raw.split('|', limit = 3)
        if (parts.size < 3) return null
        val crc = parts[1].toIntOrNull() ?: return null
        return DoneFile(crc, parts[2])
    }

    override fun markDone(key: String, crc: Int, location: String) {
        prefs.edit().putString(DONE + key, System.currentTimeMillis().toString() + "|" + crc + "|" + location).apply()
    }

    override fun forget(key: String) {
        prefs.edit().remove(DONE + key).apply()
    }

    override fun flush() {
        // the transfer broke (or ended): write what is known right now, so that it survives the app being closed
        prefs.edit().commit()
    }

    /** Is a file under [dir] recorded as complete? (a waiting folder with such a file belongs to a transfer to continue) */
    fun hasCompleteUnder(dir: File): Boolean {
        val prefix = dir.path + File.separator
        return prefs.all.any { (k, v) ->
            k.startsWith(DONE) && (v as? String)?.split('|', limit = 3)?.getOrNull(2)?.startsWith(prefix) == true
        }
    }

    // ---- half-written MediaStore rows

    fun partUri(name: String): Uri? {
        val raw = prefs.getString(PART + name, null) ?: return null
        val uri = raw.substringAfter('|', "")
        return if (uri.isEmpty()) null else Uri.parse(uri)
    }

    fun rememberPart(name: String, uri: Uri) {
        prefs.edit().putString(PART + name, System.currentTimeMillis().toString() + "|" + uri).apply()
    }

    fun forgetPart(name: String) {
        prefs.edit().remove(PART + name).apply()
    }

    // ---- folders that may hold hidden half files (".mw-<hash>.part")

    /** A folder a resumable sink writes into: its old half files are cleaned up by [prune]. */
    fun rememberDir(dir: File) {
        prefs.edit().putString(DIR + dir.path, System.currentTimeMillis().toString()).apply()
    }

    // ---- housekeeping

    /** Called when a session starts. Forgets what is too old and deletes the half files that belonged to it. */
    fun prune(now: Long = System.currentTimeMillis()) {
        val resolver: ContentResolver = app.contentResolver
        val edit = prefs.edit()
        for ((k, v) in prefs.all) {
            val raw = v as? String ?: continue
            if (k.startsWith(DIR)) {
                // only half files older than KEEP_MS go; the folder is forgotten once none is left
                val dir = File(k.removePrefix(DIR))
                runCatching { deleteOldParts(dir, now) }
                if (!dir.isDirectory || !hasParts(dir)) edit.remove(k)
                continue
            }
            val time = raw.substringBefore('|').toLongOrNull() ?: 0L
            if (now - time <= KEEP_MS) continue
            if (k.startsWith(PART)) {
                val uri = raw.substringAfter('|', "")
                if (uri.isNotEmpty()) runCatching { resolver.delete(Uri.parse(uri), null, null) }
                edit.remove(k)
            } else if (k.startsWith(DONE)) {
                edit.remove(k)
            }
        }
        edit.apply()
    }

    private fun hasParts(dir: File): Boolean =
        dir.walkTopDown().any { it.isFile && JavaFileSink.isPartName(it.name) }

    companion object {
        private const val PREFS = "transfer_resume"
        private const val DONE = "done:"
        private const val PART = "part:"
        private const val DIR = "dir:"

        /** How long a broken transfer can still be continued. */
        const val KEEP_MS = 24L * 60 * 60 * 1000

        /** Deletes files in [dir] (recursively) that nothing has touched for [KEEP_MS]; empty folders go too. */
        fun deleteOldFiles(dir: File, now: Long = System.currentTimeMillis()) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (child.isDirectory) {
                    deleteOldFiles(child, now)
                    if (child.list().isNullOrEmpty()) child.delete()
                } else if (now - child.lastModified() > KEEP_MS) {
                    child.delete()
                }
            }
        }

        /** Hidden half files (".mw-<hash>.part") left in [dir] by transfers that were never continued. */
        fun deleteOldParts(dir: File, now: Long = System.currentTimeMillis()) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (child.isDirectory) {
                    deleteOldParts(child, now)
                } else if (JavaFileSink.isPartName(child.name) && now - child.lastModified() > KEEP_MS) {
                    child.delete()
                }
            }
        }
    }
}
