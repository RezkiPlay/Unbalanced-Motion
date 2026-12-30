package app.absentmotion.engine

import android.util.Log
import app.absentmotion.library.PreviewImageOptimization
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.EncodedOrigin
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object PreviewImageCache {
    private const val TAG = "AMPreviewImg"
    const val DEFAULT_MAX_SIDE = 2048
    const val DEFAULT_VRAM_BUDGET = 96L shl 20
    private const val MIN_SHRINK_SIDE = 256
    private const val DISK_CACHE_CAP = 256L shl 20
    private const val DISK_CACHE_TARGET = 192L shl 20
    private val SKIP_EXTENSIONS = setOf("gif", "svg")
    private val locks = ConcurrentHashMap<String, Any>()
    private val boundsCache = ConcurrentHashMap<String, Size>()
    private const val MAX_BOUNDS_CACHE = 2048

    data class Size(val width: Int, val height: Int)

    fun plan(
        sizes: Map<String, Size>,
        maxSideCap: Int = DEFAULT_MAX_SIDE,
        budgetBytes: Long = DEFAULT_VRAM_BUDGET,
    ): Map<String, Size> {
        if (sizes.isEmpty()) return emptyMap()
        val cap = maxSideCap.coerceAtLeast(MIN_SHRINK_SIDE)
        val capped = LinkedHashMap<String, Size>(sizes.size)
        for ((uri, sz) in sizes) {
            if (sz.width <= 0 || sz.height <= 0) continue
            val longest = maxOf(sz.width, sz.height)
            if (longest > cap) {
                val ratio = cap.toDouble() / longest
                capped[uri] = Size(
                    maxOf(1, (sz.width * ratio).roundToInt()),
                    maxOf(1, (sz.height * ratio).roundToInt()),
                )
            } else {
                capped[uri] = sz
            }
        }
        val totalBytes = capped.values.sumOf { it.width.toLong() * it.height * 4L }
        val result = LinkedHashMap<String, Size>()
        if (totalBytes <= budgetBytes) {
            for ((uri, target) in capped) {
                val orig = sizes.getValue(uri)
                if (target.width < orig.width || target.height < orig.height) result[uri] = target
            }
            return result
        }
        var fixedBytes = 0L
        var shrinkableBytes = 0L
        for (sz in capped.values) {
            val bytes = sz.width.toLong() * sz.height * 4L
            if (maxOf(sz.width, sz.height) <= MIN_SHRINK_SIDE) fixedBytes += bytes else shrinkableBytes += bytes
        }
        val available = maxOf(budgetBytes / 4, budgetBytes - fixedBytes)
        val scale = if (shrinkableBytes > 0) sqrt(available.toDouble() / shrinkableBytes.toDouble()).coerceIn(0.05, 1.0) else 1.0
        for ((uri, sz) in capped) {
            val orig = sizes.getValue(uri)
            val longest = maxOf(sz.width, sz.height)
            val target = if (longest <= MIN_SHRINK_SIDE) {
                sz
            } else {
                val effective = maxOf(scale, MIN_SHRINK_SIDE.toDouble() / longest)
                Size(
                    maxOf(1, (sz.width * effective).roundToInt()),
                    maxOf(1, (sz.height * effective).roundToInt()),
                )
            }
            if (target.width < orig.width || target.height < orig.height) result[uri] = target
        }
        return result
    }

    fun probeBounds(file: File): Size? {
        if (!file.isFile || file.extension.lowercase() in SKIP_EXTENSIONS) return null
        val cacheKey = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        boundsCache[cacheKey]?.let { return it }
        val fromImageIo = runCatching {
            ImageIO.createImageInputStream(file)?.use { stream ->
                ImageIO.getImageReaders(stream).asSequence().firstOrNull()?.let { reader ->
                    try {
                        reader.input = stream
                        val w = reader.getWidth(0)
                        val h = reader.getHeight(0)
                        if (w > 0 && h > 0) Size(w, h) else null
                    } finally {
                        reader.dispose()
                    }
                }
            }
        }.getOrNull()
        val found = fromImageIo ?: runCatching {
            Data.makeFromBytes(file.readBytes()).use { data ->
                Codec.makeFromData(data).use { codec ->
                    if (codec.width > 0 && codec.height > 0) Size(codec.width, codec.height) else null
                }
            }
        }.getOrNull()
        if (found != null) {
            if (boundsCache.size >= MAX_BOUNDS_CACHE) boundsCache.clear()
            boundsCache[cacheKey] = found
        }
        return found
    }

    fun proxyFile(file: File, target: Size, raw: Boolean, cacheRoot: File): File {
        val dir = File(cacheRoot, "preview-img")
        val key = fingerprint(file, target, raw)
        val out = File(dir, "$key.png")
        if (out.isFile && out.length() > 0L) return out
        val lock = locks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            if (out.isFile && out.length() > 0L) return out
            dir.mkdirs()
            val encoded = renderScaledPng(file, target, raw) ?: return file
            val tmp = File(dir, "$key-${Thread.currentThread().id}.tmp")
            return try {
                tmp.writeBytes(encoded)
                try {
                    Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: Exception) {
                    Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                pruneIfNeeded(dir)
                out
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                Log.w(TAG, "preview proxy write failed for ${file.name}", e)
                file
            }
        }
    }

    private fun renderScaledPng(file: File, target: Size, raw: Boolean): ByteArray? = runCatching {
        val bytes = file.readBytes()
        Data.makeFromBytes(bytes).use { data ->
            Codec.makeFromData(data).use { codec ->
                if (codec.encodedOrigin != EncodedOrigin.TOP_LEFT) return null
                if (codec.width <= target.width && codec.height <= target.height) return null
                val colorSpace = if (raw) null else codec.imageInfo.colorSpace
                val alpha = if (codec.imageInfo.isOpaque) ColorAlphaType.OPAQUE else ColorAlphaType.PREMUL
                val decodeInfo = ImageInfo(codec.width, codec.height, ColorType.N32, alpha, colorSpace)
                Bitmap().use { srcBmp ->
                    srcBmp.allocPixels(decodeInfo)
                    codec.readPixels(srcBmp)
                    Image.makeFromBitmap(srcBmp).use { srcImg ->
                        val dstInfo = decodeInfo.withWidthHeight(target.width, target.height)
                        Surface.makeRaster(dstInfo).use { surface ->
                            surface.canvas.clear(0)
                            surface.canvas.drawImageRect(
                                srcImg,
                                Rect.makeWH(srcImg.width.toFloat(), srcImg.height.toFloat()),
                                Rect.makeWH(target.width.toFloat(), target.height.toFloat()),
                                FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR),
                                null,
                                true,
                            )
                            surface.makeImageSnapshot().use { snap ->
                                snap.encodeToData(EncodedImageFormat.PNG)?.use { it.bytes }
                            }
                        }
                    }
                }
            }
        }
    }.getOrNull()

    suspend fun resolveAll(
        files: Map<String, File>,
        raw: Boolean,
        cacheRoot: File?,
        maxSideCap: Int = DEFAULT_MAX_SIDE,
        budgetBytes: Long = DEFAULT_VRAM_BUDGET,
    ): Map<String, File> {
        if (files.isEmpty() || cacheRoot == null || !PreviewImageOptimization.enabled.value) return files
        return withContext(Dispatchers.Default) {
            val unique = files.values.distinctBy { it.absolutePath }
            val boundsByPath = coroutineScope {
                unique.map { f -> async { f.absolutePath to probeBounds(f) } }.awaitAll()
            }.mapNotNull { (path, sz) -> sz?.let { path to it } }.toMap()
            val sizesByUri = files.mapNotNull { (uri, f) -> boundsByPath[f.absolutePath]?.let { uri to it } }.toMap()
            val targets = plan(sizesByUri, maxSideCap, budgetBytes)
            if (targets.isEmpty()) return@withContext files
            val resolvedByRequest = coroutineScope {
                targets.entries
                    .map { (uri, sz) -> files.getValue(uri) to sz }
                    .distinctBy { (f, sz) -> "${f.absolutePath}|${sz.width}x${sz.height}" }
                    .map { (f, sz) -> async { ("${f.absolutePath}|${sz.width}x${sz.height}") to proxyFile(f, sz, raw, cacheRoot) } }
                    .awaitAll()
            }.toMap()
            files.mapValues { (uri, orig) ->
                val target = targets[uri] ?: return@mapValues orig
                resolvedByRequest["${orig.absolutePath}|${target.width}x${target.height}"] ?: orig
            }
        }
    }

    private fun fingerprint(file: File, target: Size, raw: Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val input = "${file.absolutePath}|${file.length()}|${file.lastModified()}|${target.width}x${target.height}|$raw"
        return digest.digest(input.toByteArray(Charsets.UTF_8)).take(12).joinToString("") { "%02x".format(it) }
    }

    private fun pruneIfNeeded(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".png") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= DISK_CACHE_CAP) return
        files.sortBy { it.lastModified() }
        for (f in files) {
            if (total <= DISK_CACHE_TARGET) break
            val size = f.length()
            if (f.delete()) total -= size
        }
    }
}
