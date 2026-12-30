package app.absentmotion.model

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater
import kotlin.math.abs

data class PsdImportResult(
    val layers: List<XmlNode>,
    val media: List<MediaDeclaration>,
    val layerCount: Int,
    val groupCount: Int,
    val width: Int,
    val height: Int,
)

sealed class PsdNode {
    abstract val name: String
    abstract val visible: Boolean
    abstract val opacity: Int
    abstract val blend: String
    abstract val clipping: Boolean

    data class PixelLayer(
        override val name: String,
        override val visible: Boolean,
        override val opacity: Int,
        override val blend: String,
        override val clipping: Boolean,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val rgba: ByteArray,
    ) : PsdNode()

    data class Group(
        override val name: String,
        override val visible: Boolean,
        override val opacity: Int,
        override val blend: String,
        override val clipping: Boolean,
        val children: List<PsdNode>,
    ) : PsdNode()
}

data class PsdDocument(
    val width: Int,
    val height: Int,
    val nodes: List<PsdNode>,
)

object PsdParser {
    private val PSB_LONG_KEYS = setOf(
        "LMsk", "Lr16", "Lr32", "Layr", "Mt16", "Mt32", "Mtrn",
        "Alph", "FMsk", "lnk2", "FEid", "FXid", "PxSD",
    )

    private val BLEND_MAP = mapOf(
        "norm" to "normal",
        "pass" to "normal",
        "mul " to "multiply",
        "dark" to "darken",
        "dkCl" to "darker-color",
        "idiv" to "color-burn",
        "lbrn" to "linear-burn",
        "scrn" to "screen",
        "lite" to "lighten",
        "lgCl" to "lighter-color",
        "div " to "color-dodge",
        "lddg" to "linear-dodge",
        "over" to "overlay",
        "sLit" to "soft-light",
        "hLit" to "hard-light",
        "vLit" to "vivid-light",
        "lLit" to "linear-light",
        "pLit" to "pin-light",
        "diff" to "diff",
        "smud" to "exclusion",
        "fsub" to "subtract",
        "fdiv" to "divide",
        "hue " to "hue",
        "sat " to "saturation",
        "colr" to "color",
        "lum " to "luminance",
    )

    private data class ChannelInfo(val id: Int, val length: Long)

    private data class LayerRecord(
        val top: Int,
        val left: Int,
        val bottom: Int,
        val right: Int,
        val channels: List<ChannelInfo>,
        val blend: String,
        val opacity: Int,
        val clipping: Boolean,
        val visible: Boolean,
        val name: String,
        val sectionType: Int, // 0 = normal, 1 = open folder, 2 = closed folder, 3 = folder end divider
        val maskTop: Int = 0,
        val maskLeft: Int = 0,
        val maskBottom: Int = 0,
        val maskRight: Int = 0,
        val maskDefault: Int = 255,
        val maskEnabled: Boolean = false,
    )

    private class Reader(private val data: ByteArray) {
        var pos: Int = 0
        val remaining: Int get() = (data.size - pos).coerceAtLeast(0)

        fun skip(n: Long) {
            pos = (pos + n).coerceIn(0L, data.size.toLong()).toInt()
        }

        fun u8(): Int = if (pos < data.size) data[pos++].toInt() and 0xff else 0

        fun i8(): Int = if (pos < data.size) data[pos++].toInt() else 0

        fun u16(): Int = (u8() shl 8) or u8()

        fun i16(): Int = u16().toShort().toInt()

        fun i32(): Int = (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()

        fun u32(): Long = i32().toLong() and 0xffffffffL

        fun i64(): Long = (i32().toLong() shl 32) or (i32().toLong() and 0xffffffffL)

        fun len(psb: Boolean): Long = if (psb) i64() else u32()

        fun ascii(n: Int): String {
            if (n <= 0 || pos + n > data.size) return ""
            val s = String(data, pos, n, Charsets.ISO_8859_1)
            pos += n
            return s
        }

        fun bytes(n: Int): ByteArray {
            val take = n.coerceIn(0, remaining)
            val out = data.copyOfRange(pos, pos + take)
            pos += take
            return out
        }

        fun slice(start: Int, end: Int): ByteArray =
            data.copyOfRange(start.coerceIn(0, data.size), end.coerceIn(start.coerceIn(0, data.size), data.size))
    }

    fun parse(bytes: ByteArray): PsdDocument {
        val r = Reader(bytes)
        if (bytes.size < 26 || r.ascii(4) != "8BPS") throw IllegalArgumentException("Not a valid PSD file")
        val version = r.u16()
        if (version != 1 && version != 2) throw IllegalArgumentException("Unsupported PSD version: $version")
        val psb = version == 2
        r.skip(6) // reserved
        val fileChannels = r.u16()
        val height = r.i32()
        val width = r.i32()
        val depth = r.u16()
        val colorMode = r.u16()
        if (width <= 0 || height <= 0 || width > 32768 || height > 32768) {
            throw IllegalArgumentException("Invalid PSD dimensions: ${width}x$height")
        }
        if (depth != 8 && depth != 16) {
            throw IllegalArgumentException("Unsupported PSD bit depth: $depth (supported: 8-bit and 16-bit)")
        }
        if (colorMode !in setOf(1, 3, 4)) {
            throw IllegalArgumentException("Unsupported PSD color mode: $colorMode (supported: Grayscale, RGB, CMYK)")
        }

        // Section 2: Color Mode Data
        val colorModeLen = r.u32()
        r.skip(colorModeLen)

        // Section 3: Image Resources
        val resourcesLen = r.u32()
        r.skip(resourcesLen)

        // Section 4: Layer and Mask Information
        val layerMaskLen = r.len(psb)
        val layerMaskEnd = (r.pos + layerMaskLen).coerceAtMost(bytes.size.toLong()).toInt()
        val nodes = ArrayList<PsdNode>()

        if (layerMaskLen > 0L) {
            val layerInfoLen = r.len(psb)
            val layerInfoEnd = (r.pos + layerInfoLen).coerceAtMost(layerMaskEnd.toLong()).toInt()
            if (layerInfoLen > 0L && r.pos + 2 <= layerInfoEnd) {
                val rawCount = r.i16()
                val layerCount = abs(rawCount)
                val records = ArrayList<LayerRecord>(layerCount)
                repeat(layerCount) {
                    if (r.pos >= layerInfoEnd) return@repeat
                    records += readLayerRecord(r, psb, layerInfoEnd)
                }

                // Decode channel image data for every layer record in order
                val decoded = ArrayList<Pair<LayerRecord, ByteArray?>>(records.size)
                for (rec in records) {
                    val w = (rec.right - rec.left).coerceAtLeast(0)
                    val h = (rec.bottom - rec.top).coerceAtLeast(0)
                    val layerPixelsValid = w > 0 && h > 0 && w.toLong() * h.toLong() <= 64_000_000L
                    val channelPixels = HashMap<Int, ByteArray>()
                    var maskPixels: ByteArray? = null
                    for (ch in rec.channels) {
                        val chStart = r.pos
                        val chEnd = (chStart + ch.length).coerceAtMost(layerInfoEnd.toLong()).toInt()
                        if (ch.id == -2) {
                            val mw = (rec.maskRight - rec.maskLeft).coerceAtLeast(0)
                            val mh = (rec.maskBottom - rec.maskTop).coerceAtLeast(0)
                            if (rec.maskEnabled && mw > 0 && mh > 0 && mw.toLong() * mh.toLong() <= 64_000_000L && chEnd - chStart >= 2) {
                                maskPixels = decodeChannel(r, chEnd, mw, mh, depth, psb)
                            }
                        } else if (layerPixelsValid && rec.sectionType == 0 && ch.id in setOf(-1, 0, 1, 2, 3) && chEnd - chStart >= 2) {
                            decodeChannel(r, chEnd, w, h, depth, psb)?.let { channelPixels[ch.id] = it }
                        }
                        r.pos = chEnd
                    }
                    val rgba = if (rec.sectionType == 0 && layerPixelsValid) {
                        assembleRgba(rec, w, h, colorMode, channelPixels, maskPixels)
                    } else null
                    decoded += rec to rgba
                }

                // Build nested tree from bottom-to-top PSD layer order
                val stack = ArrayDeque<MutableList<PsdNode>>()
                stack.addLast(nodes)
                for ((rec, rgba) in decoded) {
                    when (rec.sectionType) {
                        3 -> stack.addLast(ArrayList())
                        1, 2 -> {
                            val children = if (stack.size > 1) stack.removeLast() else ArrayList()
                            if (children.isNotEmpty()) {
                                stack.last().add(
                                    PsdNode.Group(
                                        name = rec.name.ifBlank { "Group" },
                                        visible = rec.visible,
                                        opacity = rec.opacity,
                                        blend = rec.blend,
                                        clipping = rec.clipping,
                                        children = children,
                                    ),
                                )
                            }
                        }
                        else -> {
                            if (rgba != null && hasVisiblePixels(rgba)) {
                                stack.last().add(
                                    PsdNode.PixelLayer(
                                        name = rec.name.ifBlank { "Layer" },
                                        visible = rec.visible,
                                        opacity = rec.opacity,
                                        blend = rec.blend,
                                        clipping = rec.clipping,
                                        left = rec.left,
                                        top = rec.top,
                                        width = rec.right - rec.left,
                                        height = rec.bottom - rec.top,
                                        rgba = rgba,
                                    ),
                                )
                            }
                        }
                    }
                }
                while (stack.size > 1) {
                    val orphan = stack.removeLast()
                    stack.last().addAll(orphan)
                }
            }
        }

        // Fallback: if PSD has no pixel layers (flattened PSD), decode merged Section 5 Image Data
        r.pos = layerMaskEnd
        if (nodes.isEmpty() && r.remaining >= 2 && fileChannels >= 1) {
            decodeMergedImage(r, width, height, fileChannels, depth, colorMode, psb)?.let { rgba ->
                nodes.add(
                    PsdNode.PixelLayer(
                        name = "Background",
                        visible = true,
                        opacity = 255,
                        blend = "normal",
                        clipping = false,
                        left = 0,
                        top = 0,
                        width = width,
                        height = height,
                        rgba = rgba,
                    ),
                )
            }
        }

        return PsdDocument(width, height, nodes)
    }

    private fun readLayerRecord(r: Reader, psb: Boolean, limit: Int): LayerRecord {
        val top = r.i32()
        val left = r.i32()
        val bottom = r.i32()
        val right = r.i32()
        val numChannels = r.u16()
        val channels = ArrayList<ChannelInfo>(numChannels)
        repeat(numChannels) {
            val id = r.i16()
            val len = r.len(psb)
            channels += ChannelInfo(id, len)
        }
        val sig = r.ascii(4)
        if (sig != "8BIM") throw IllegalArgumentException("Corrupt PSD layer signature: $sig")
        val blendKey = r.ascii(4)
        val opacity = r.u8()
        val clipping = r.u8() == 1
        val flags = r.u8()
        val visible = (flags and 2) == 0
        r.skip(1) // filler
        val extraLen = r.u32()
        val extraEnd = (r.pos + extraLen).coerceAtMost(limit.toLong()).toInt()

        // Mask data
        var maskTop = 0
        var maskLeft = 0
        var maskBottom = 0
        var maskRight = 0
        var maskDefault = 255
        var maskEnabled = false
        val maskDataLen = r.u32()
        val maskEnd = (r.pos + maskDataLen).coerceAtMost(extraEnd.toLong()).toInt()
        if (maskDataLen >= 20L) {
            maskTop = r.i32()
            maskLeft = r.i32()
            maskBottom = r.i32()
            maskRight = r.i32()
            maskDefault = r.u8()
            val maskFlags = r.u8()
            maskEnabled = (maskFlags and 2) == 0 // bit 1 = mask disabled
        }
        r.pos = maskEnd

        // Layer blending ranges
        val rangesLen = r.u32()
        r.skip(rangesLen)
        if (r.pos > extraEnd) r.pos = extraEnd

        // Layer name (Pascal string padded to multiple of 4 bytes)
        val nameLen = if (r.pos < extraEnd) r.u8() else 0
        var layerName = r.ascii(nameLen.coerceAtMost((extraEnd - r.pos).coerceAtLeast(0)))
        val pad = (4 - ((1 + nameLen) % 4)) % 4
        r.skip(pad.toLong())

        var sectionType = 0
        var sectionBlend: String? = null

        // Additional Layer Information blocks
        while (r.pos + 12 <= extraEnd) {
            val blockSig = r.ascii(4)
            if (blockSig != "8BIM" && blockSig != "8B64") break
            val key = r.ascii(4)
            val blockLen = if (psb && key in PSB_LONG_KEYS) r.i64() else r.u32()
            val blockStart = r.pos
            val blockEnd = (blockStart + blockLen).coerceAtMost(extraEnd.toLong()).toInt()
            when (key) {
                "luni" -> {
                    if (blockEnd - blockStart >= 4) {
                        val charCount = r.i32().coerceIn(0, (blockEnd - r.pos) / 2)
                        val utf16 = r.bytes(charCount * 2)
                        val decodedName = String(utf16, Charsets.UTF_16BE).trimEnd('\u0000')
                        if (decodedName.isNotEmpty()) layerName = decodedName
                    }
                }
                "lsct", "lsdk" -> {
                    if (blockEnd - blockStart >= 4) {
                        sectionType = r.i32()
                        if (blockEnd - r.pos >= 8 && r.ascii(4) == "8BIM") {
                            sectionBlend = r.ascii(4)
                        }
                    }
                }
            }
            r.pos = blockEnd
            // Some writers pad additional blocks to 2-byte boundary
            if ((blockLen and 1L) != 0L && r.pos < extraEnd) {
                val peek = r.slice(r.pos, (r.pos + 4).coerceAtMost(extraEnd))
                val peekStr = String(peek, Charsets.ISO_8859_1)
                if (peekStr != "8BIM" && peekStr != "8B64") r.pos++
            }
        }
        r.pos = extraEnd

        val effectiveBlendKey = sectionBlend ?: blendKey
        return LayerRecord(
            top = top,
            left = left,
            bottom = bottom,
            right = right,
            channels = channels,
            blend = BLEND_MAP[effectiveBlendKey] ?: "normal",
            opacity = opacity,
            clipping = clipping,
            visible = visible,
            name = layerName,
            sectionType = sectionType,
            maskTop = maskTop,
            maskLeft = maskLeft,
            maskBottom = maskBottom,
            maskRight = maskRight,
            maskDefault = maskDefault,
            maskEnabled = maskEnabled,
        )
    }

    private fun decodeChannel(r: Reader, chEnd: Int, w: Int, h: Int, depth: Int, psb: Boolean): ByteArray? {
        val compression = r.u16()
        val bytesPerSample = depth / 8
        val rowBytes = w * bytesPerSample
        val raw = when (compression) {
            0 -> {
                val needed = rowBytes * h
                if (r.pos + needed > chEnd) return null
                r.bytes(needed)
            }
            1 -> {
                val counts = IntArray(h) { if (psb) r.i32() else r.u16() }
                val out = ByteArray(rowBytes * h)
                for (y in 0 until h) {
                    val rowEnd = (r.pos + counts[y]).coerceAtMost(chEnd)
                    decodePackBitsRow(r, rowEnd, out, y * rowBytes, rowBytes)
                    r.pos = rowEnd
                }
                out
            }
            2, 3 -> {
                val compressed = r.slice(r.pos, chEnd)
                r.pos = chEnd
                val inflated = inflateZip(compressed, rowBytes * h) ?: return null
                if (compression == 3) unapplyZipPrediction(inflated, w, h, bytesPerSample)
                inflated
            }
            else -> return null
        }
        return if (bytesPerSample == 1) raw else downsample16To8(raw, w * h)
    }

    private fun decodePackBitsRow(r: Reader, rowEnd: Int, dst: ByteArray, dstOffset: Int, rowBytes: Int) {
        var out = 0
        while (r.pos < rowEnd && out < rowBytes) {
            val header = r.i8()
            when {
                header in 0..127 -> {
                    val count = (header + 1).coerceAtMost(rowBytes - out).coerceAtMost(rowEnd - r.pos)
                    for (i in 0 until count) dst[dstOffset + out++] = r.u8().toByte()
                }
                header in -127..-1 -> {
                    if (r.pos >= rowEnd) break
                    val value = r.u8().toByte()
                    val count = (1 - header).coerceAtMost(rowBytes - out)
                    for (i in 0 until count) dst[dstOffset + out++] = value
                }
                else -> Unit // -128 is a PackBits no-op
            }
        }
    }

    private fun inflateZip(compressed: ByteArray, expectedBytes: Int): ByteArray? = runCatching {
        val inflater = Inflater()
        try {
            inflater.setInput(compressed)
            val out = ByteArray(expectedBytes)
            var offset = 0
            while (!inflater.finished() && offset < expectedBytes) {
                val n = inflater.inflate(out, offset, expectedBytes - offset)
                if (n <= 0) break
                offset += n
            }
            out
        } finally {
            inflater.end()
        }
    }.getOrNull()

    private fun unapplyZipPrediction(data: ByteArray, w: Int, h: Int, bytesPerSample: Int) {
        val rowBytes = w * bytesPerSample
        if (bytesPerSample == 1) {
            for (y in 0 until h) {
                val base = y * rowBytes
                for (x in 1 until rowBytes) {
                    data[base + x] = ((data[base + x].toInt() + data[base + x - 1].toInt()) and 0xff).toByte()
                }
            }
        } else if (bytesPerSample == 2) {
            for (y in 0 until h) {
                val base = y * rowBytes
                for (x in 1 until w) {
                    val prev = ((data[base + (x - 1) * 2].toInt() and 0xff) shl 8) or (data[base + (x - 1) * 2 + 1].toInt() and 0xff)
                    val delta = ((data[base + x * 2].toInt() and 0xff) shl 8) or (data[base + x * 2 + 1].toInt() and 0xff)
                    val sum = (prev + delta) and 0xffff
                    data[base + x * 2] = (sum ushr 8).toByte()
                    data[base + x * 2 + 1] = (sum and 0xff).toByte()
                }
            }
        }
    }

    private fun downsample16To8(src: ByteArray, pixels: Int): ByteArray {
        val out = ByteArray(pixels)
        for (i in 0 until pixels) {
            val hi = src.getOrElse(i * 2) { 0 }.toInt() and 0xff
            val lo = src.getOrElse(i * 2 + 1) { 0 }.toInt() and 0xff
            val v = (hi shl 8) or lo
            // Photoshop 16-bit uses 0..32768 range in some versions or 0..65535; hi byte works accurately for standard 0..65535
            out[i] = ((v * 255 + 32767) / 65535).coerceIn(0, 255).toByte()
        }
        return out
    }

    private fun assembleRgba(
        rec: LayerRecord,
        w: Int,
        h: Int,
        colorMode: Int,
        channels: Map<Int, ByteArray>,
        maskPixels: ByteArray?,
    ): ByteArray? {
        val pixels = w * h
        val alphaCh = channels[-1]
        val rgba = ByteArray(pixels * 4)
        when (colorMode) {
            3 -> { // RGB
                val rCh = channels[0] ?: return null
                val gCh = channels[1] ?: rCh
                val bCh = channels[2] ?: rCh
                for (i in 0 until pixels) {
                    rgba[i * 4] = rCh[i]
                    rgba[i * 4 + 1] = gCh[i]
                    rgba[i * 4 + 2] = bCh[i]
                    rgba[i * 4 + 3] = alphaCh?.get(i) ?: -1
                }
            }
            1 -> { // Grayscale
                val gCh = channels[0] ?: return null
                for (i in 0 until pixels) {
                    val v = gCh[i]
                    rgba[i * 4] = v
                    rgba[i * 4 + 1] = v
                    rgba[i * 4 + 2] = v
                    rgba[i * 4 + 3] = alphaCh?.get(i) ?: -1
                }
            }
            4 -> { // CMYK (Photoshop stores inverted 255 = 0% ink, 0 = 100% ink)
                val cCh = channels[0] ?: return null
                val mCh = channels[1] ?: return null
                val yCh = channels[2] ?: return null
                val kCh = channels[3] ?: return null
                for (i in 0 until pixels) {
                    val c = cCh[i].toInt() and 0xff
                    val m = mCh[i].toInt() and 0xff
                    val y = yCh[i].toInt() and 0xff
                    val k = kCh[i].toInt() and 0xff
                    rgba[i * 4] = ((c * k) / 255).toByte()
                    rgba[i * 4 + 1] = ((m * k) / 255).toByte()
                    rgba[i * 4 + 2] = ((y * k) / 255).toByte()
                    rgba[i * 4 + 3] = alphaCh?.get(i) ?: -1
                }
            }
            else -> return null
        }

        if (rec.maskEnabled) {
            val mw = (rec.maskRight - rec.maskLeft).coerceAtLeast(0)
            val mh = (rec.maskBottom - rec.maskTop).coerceAtLeast(0)
            for (y in 0 until h) {
                val docY = rec.top + y
                for (x in 0 until w) {
                    val docX = rec.left + x
                    val mVal = if (maskPixels != null && docX >= rec.maskLeft && docX < rec.maskRight && docY >= rec.maskTop && docY < rec.maskBottom) {
                        maskPixels[(docY - rec.maskTop) * mw + (docX - rec.maskLeft)].toInt() and 0xff
                    } else {
                        rec.maskDefault
                    }
                    val idx = (y * w + x) * 4 + 3
                    val a = rgba[idx].toInt() and 0xff
                    rgba[idx] = ((a * mVal + 127) / 255).toByte()
                }
            }
        }
        return rgba
    }

    private fun decodeMergedImage(r: Reader, w: Int, h: Int, channels: Int, depth: Int, colorMode: Int, psb: Boolean): ByteArray? {
        val compression = r.u16()
        val bytesPerSample = depth / 8
        val rowBytes = w * bytesPerSample
        val count = channels.coerceAtMost(5)
        val planeMap = HashMap<Int, ByteArray>()
        when (compression) {
            0 -> {
                for (c in 0 until count) {
                    val needed = rowBytes * h
                    if (r.remaining < needed) break
                    val raw = r.bytes(needed)
                    planeMap[c] = if (bytesPerSample == 1) raw else downsample16To8(raw, w * h)
                }
            }
            1 -> {
                val counts = IntArray(channels * h) { if (psb) r.i32() else r.u16() }
                for (c in 0 until channels) {
                    val out = if (c < count) ByteArray(rowBytes * h) else null
                    for (y in 0 until h) {
                        val rowLen = counts[c * h + y]
                        val rowEnd = (r.pos + rowLen).coerceAtMost(r.pos + r.remaining)
                        if (out != null) decodePackBitsRow(r, rowEnd, out, y * rowBytes, rowBytes)
                        r.pos = rowEnd
                    }
                    if (out != null) planeMap[c] = if (bytesPerSample == 1) out else downsample16To8(out, w * h)
                }
            }
            else -> return null
        }
        val mapped = HashMap<Int, ByteArray>()
        when (colorMode) {
            3 -> {
                planeMap[0]?.let { mapped[0] = it }
                planeMap[1]?.let { mapped[1] = it }
                planeMap[2]?.let { mapped[2] = it }
                planeMap[3]?.let { mapped[-1] = it }
            }
            1 -> {
                planeMap[0]?.let { mapped[0] = it }
                planeMap[1]?.let { mapped[-1] = it }
            }
            4 -> {
                planeMap[0]?.let { mapped[0] = it }
                planeMap[1]?.let { mapped[1] = it }
                planeMap[2]?.let { mapped[2] = it }
                planeMap[3]?.let { mapped[3] = it }
                planeMap[4]?.let { mapped[-1] = it }
            }
        }
        val dummy = LayerRecord(0, 0, h, w, emptyList(), "normal", 255, false, true, "Background", 0)
        return assembleRgba(dummy, w, h, colorMode, mapped, null)
    }

    private fun hasVisiblePixels(rgba: ByteArray): Boolean {
        var i = 3
        while (i < rgba.size) {
            if (rgba[i].toInt() != 0) return true
            i += 4
        }
        return false
    }
}

fun importPsdToScene(
    bytes: ByteArray,
    outputDir: File,
    host: Scene,
    startTime: Int,
    endTime: Int,
    preserveGroups: Boolean = true,
): PsdImportResult {
    val doc = PsdParser.parse(bytes)
    outputDir.mkdirs()
    val nextId = host.freeLayerIds()
    val mediaOut = ArrayList<MediaDeclaration>()
    var layerCount = 0
    var groupCount = 0
    val scale = minOf(host.width.toFloat() / doc.width.coerceAtLeast(1), host.height.toFloat() / doc.height.coerceAtLeast(1))
    val originX = (host.width - doc.width * scale) / 2f
    val originY = (host.height - doc.height * scale) / 2f
    val duration = (endTime - startTime).coerceAtLeast(1)

    fun safeFileName(name: String, index: Int): String {
        val cleaned = name.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(40)
        return "${index.toString().padStart(3, '0')}_${cleaned.ifEmpty { "layer" }}.png"
    }

    fun writePngFile(rgba: ByteArray, w: Int, h: Int, file: File) {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.isPremultiplied = false
        try {
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
            file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        } finally {
            bitmap.recycle()
        }
    }

    fun convertNodes(nodes: List<PsdNode>, localStart: Int, localEnd: Int): List<XmlNode> {
        val result = ArrayList<XmlNode>()
        for (node in nodes) {
            when (node) {
                is PsdNode.PixelLayer -> {
                    layerCount++
                    val pngFile = File(outputDir, safeFileName(node.name, layerCount))
                    writePngFile(node.rgba, node.width, node.height, pngFile)
                    val uri = pngFile.toURI().toString()
                    mediaOut += MediaDeclaration(
                        XmlNode(
                            "media",
                            linkedMapOf(
                                "uri" to uri,
                                "filename" to pngFile.name,
                                "title" to node.name,
                                "type" to "image/png",
                                "size" to "${pngFile.length()}",
                                "width" to "${node.width}",
                                "height" to "${node.height}",
                                "duration" to "0",
                                "orientation" to "0",
                            ),
                        ),
                    )
                    val cx = originX + (node.left + node.width / 2f) * scale
                    val cy = originY + (node.top + node.height / 2f) * scale
                    val halfW = (node.width * scale) / 2f
                    val halfH = (node.height * scale) / 2f
                    val attrs = linkedMapOf(
                        "id" to "${nextId()}",
                        "label" to node.name,
                        "startTime" to "$localStart",
                        "endTime" to "$localEnd",
                        "fillType" to "media",
                        "fillImage" to uri,
                        "mediaFillMode" to "stretch",
                        "s" to ".rect",
                    )
                    if (!node.visible) attrs["hidden"] = "true"
                    if (node.blend != "normal") attrs["blending"] = node.blend
                    if (node.clipping) attrs["clippingMask"] = "true"
                    val transformChildren = mutableListOf(
                        XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(cx, cy, 0f)))),
                    )
                    if (node.opacity < 255) {
                        transformChildren += XmlNode("opacity", mapOf("value" to formatFloats(floatArrayOf(node.opacity / 255f))))
                    }
                    result += XmlNode(
                        "shape",
                        attrs,
                        listOf(
                            XmlNode("transform", children = transformChildren),
                            XmlNode("property", mapOf("name" to "size", "type" to "vec2", "value" to formatFloats(floatArrayOf(halfW, halfH)))),
                        ),
                    )
                }
                is PsdNode.Group -> {
                    if (!preserveGroups) {
                        result += convertNodes(node.children, localStart, localEnd)
                    } else {
                        val innerChildren = convertNodes(node.children, 0, (localEnd - localStart).coerceAtLeast(1))
                        if (innerChildren.isEmpty()) continue
                        groupCount++
                        val attrs = linkedMapOf(
                            "id" to "${nextId()}",
                            "label" to node.name,
                            "startTime" to "$localStart",
                            "endTime" to "$localEnd",
                        )
                        if (!node.visible) attrs["hidden"] = "true"
                        if (node.blend != "normal") attrs["blending"] = node.blend
                        if (node.clipping) attrs["clippingMask"] = "true"
                        val transformChildren = mutableListOf(
                            XmlNode("location", mapOf("value" to formatFloats(floatArrayOf(host.width / 2f, host.height / 2f, 0f)))),
                        )
                        if (node.opacity < 255) {
                            transformChildren += XmlNode("opacity", mapOf("value" to formatFloats(floatArrayOf(node.opacity / 255f))))
                        }
                        result += XmlNode(
                            "embedScene",
                            attrs,
                            listOf(
                                XmlNode("transform", children = transformChildren),
                                XmlNode(
                                    "scene",
                                    linkedMapOf(
                                        "title" to node.name,
                                        "width" to "${host.width}",
                                        "height" to "${host.height}",
                                        "exportWidth" to "${host.width}",
                                        "exportHeight" to "${host.height}",
                                        "bgcolor" to "#00000000",
                                        "totalTime" to "$duration",
                                        "fps" to "${host.fps}",
                                        "retime" to "off",
                                    ),
                                    innerChildren,
                                ),
                            ),
                        )
                    }
                }
            }
        }
        return result
    }

    val layers = convertNodes(doc.nodes, startTime, endTime)
    return PsdImportResult(
        layers = layers,
        media = mediaOut,
        layerCount = layerCount,
        groupCount = groupCount,
        width = doc.width,
        height = doc.height,
    )
}
