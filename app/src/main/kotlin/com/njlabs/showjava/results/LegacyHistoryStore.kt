package com.njlabs.showjava.results

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal data class LegacyHistory(val tree: Uri, val results: List<LegacyResult>)

internal class LegacyHistoryStore(private val context: Context) {
    private val resolver = context.contentResolver
    private val selectionFile get() = context.noBackupFilesDir.resolve("legacy-history-tree")

    suspend fun restore(): LegacyHistory? = withContext(Dispatchers.IO) {
        val tree = savedTree() ?: return@withContext null
        if (!hasReadGrant(tree)) throw IOException("Legacy folder access was revoked")
        val coroutine = currentCoroutineContext()
        LegacyHistory(tree, LegacyTree(resolver, tree).results { coroutine.ensureActive() })
    }

    suspend fun import(tree: Uri, flags: Int): LegacyHistory = withContext(Dispatchers.IO) {
        checkTreeUri(tree)
        if ((flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) throw SecurityException("Missing read grant")
        val previous = try {
            savedTree()
        } catch (_: InvalidLegacyFolder) {
            null
        }
        val coroutine = currentCoroutineContext()
        val results = LegacyTree(resolver, tree).results { coroutine.ensureActive() }
        if (results.isEmpty()) return@withContext LegacyHistory(tree, results)
        coroutine.ensureActive()

        val alreadyGranted = hasReadGrant(tree)
        if (!alreadyGranted) resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            if (tree != previous) saveTree(tree)
        } catch (error: Exception) {
            if (!alreadyGranted) releaseReadGrant(tree)
            throw error
        }
        if (tree != previous && previous != null) releaseReadGrant(previous)
        LegacyHistory(tree, results)
    }

    private fun hasReadGrant(tree: Uri): Boolean =
        resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }

    private fun releaseReadGrant(tree: Uri) {
        try {
            resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
    }

    private fun savedTree(): Uri? = try {
        Files.readAllBytes(selectionFile.toPath()).toString(Charsets.UTF_8).toUri().also(::checkTreeUri)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun saveTree(tree: Uri) {
        val target = selectionFile
        val pending = target.resolveSibling("legacy-history-tree.part")
        try {
            pending.outputStream().use {
                it.write(tree.toString().toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
    }

    private fun checkTreeUri(tree: Uri) {
        if (tree.scheme != ContentResolver.SCHEME_CONTENT || tree.authority.isNullOrBlank() ||
            !DocumentsContract.isTreeUri(tree) || tree.pathSegments.size != 2 || tree.toString().length > 4096
        ) {
            throw InvalidLegacyFolder()
        }
    }
}
