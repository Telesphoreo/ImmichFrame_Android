package com.immichframe.immichframe.frame

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import java.io.File

/**
 * Recently shown photos and the last server settings, kept on disk so the frame keeps cycling
 * photos through a Wi-Fi drop or server outage, and can even start (e.g. after a power cut,
 * when the router comes up after the frame) before the server is reachable.
 *
 * Lives in app storage rather than the cache dir so Android doesn't clear it under storage
 * pressure. Capped at [MAX_ENTRIES] photos / [MAX_BYTES], and cleared when the server URL
 * changes so another server's photos never show.
 */
class OfflineCache(context: Context, serverUrl: String) {
    private val dir = File(context.filesDir, "offline_frame")
    private val gson = Gson()

    init {
        dir.mkdirs()
        val marker = File(dir, "server.txt")
        val previous = if (marker.exists()) marker.readText() else null
        if (previous != serverUrl) {
            dir.listFiles()?.forEach { it.delete() }
            marker.writeText(serverUrl)
        }
    }

    fun saveSettings(settings: ClientSettingsDto) = safely {
        writeAtomically(File(dir, "settings.json"), gson.toJson(settings).toByteArray())
    }

    fun loadSettings(): ClientSettingsDto? = safely {
        File(dir, "settings.json").takeIf { it.exists() }
            ?.let { gson.fromJson(it.readText(), ClientSettingsDto::class.java) }
    }

    fun saveImage(asset: AssetDto, bytes: ByteArray) = safely {
        writeAtomically(imageFile(asset.id), bytes)
        writeAtomically(metaFile(asset.id), gson.toJson(asset).toByteArray())
        trim()
    }

    val hasImages: Boolean
        get() = dir.listFiles { f -> f.name.endsWith(".img") }?.isNotEmpty() == true

    /** A random saved photo that isn't [exclude]d (i.e. not on screen right now). */
    fun randomImage(exclude: Set<String>): Pair<AssetDto, ByteArray>? = safely {
        val candidates = dir.listFiles { f -> f.name.endsWith(".img") }
            ?.map { it.name.removeSuffix(".img") }
            ?.filter { it !in exclude && metaFile(it).exists() }
            .orEmpty()
        val id = candidates.randomOrNull() ?: return@safely null
        val asset = gson.fromJson(metaFile(id).readText(), AssetDto::class.java)
        asset to imageFile(id).readBytes()
    }

    private fun imageFile(id: String) = File(dir, "${sanitize(id)}.img")
    private fun metaFile(id: String) = File(dir, "${sanitize(id)}.json")
    private fun sanitize(id: String) = id.replace(Regex("[^A-Za-z0-9-]"), "_")

    /** Drops the oldest photos beyond the size and count limits. */
    private fun trim() {
        val images = dir.listFiles { f -> f.name.endsWith(".img") }
            ?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        images.forEachIndexed { index, file ->
            total += file.length()
            if (index >= MAX_ENTRIES || total > MAX_BYTES) {
                val id = file.name.removeSuffix(".img")
                file.delete()
                File(dir, "$id.json").delete()
            }
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    private inline fun <T> safely(block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        Log.w("OfflineCache", "Offline cache error: ${e.message}")
        null
    }

    companion object {
        private const val MAX_ENTRIES = 60
        private const val MAX_BYTES = 64L * 1024 * 1024
    }
}
