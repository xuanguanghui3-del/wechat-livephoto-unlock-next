package me.livephoto.assist

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Locale

/**
 * 实况照片识别、流式视频提取与导出（纯 JVM，无 Android 依赖，便于单元测试）。
 *
 * 性能优化：
 *  1. 内存 LRU 缓存（按 path|length|lastModified 键，不往微信数据目录写任何文件）。
 *  2. 非动态格式扩展名（png/gif/webp/bmp/svg）直接跳过，零磁盘 I/O。
 *  3. 先读文件头 128KB：解析 Pixel / Android XMP（MotionPhoto / MicroVideo）及偏移量，
 *     命中偏移直接 seek 验证 ftyp；普通 JPEG 无 XMP 且文件尾为 FF D9 直接秒判非实况，
 *     避免原版对每张普通照片读 12MB 尾部。
 *  4. 兜底采用 256KB 分块逆向扫描 + 严格 ftyp box 校验（大小 16..512 且 4 字节对齐 + ASCII brand），
 *     防止普通 HEIC 或随机 JPEG 熵字节误判，且不分配大块连续堆内存。
 *  5. 视频提取/缩略图/导出全程 64KB 流式拷贝，支持 100MB+ 超大实况图不 OOM。
 */
internal object LivePhotoMedia {

    private const val HEAD_WINDOW = 128 * 1024
    private const val CHUNK_SIZE = 256 * 1024
    private const val DEFAULT_TAIL_LIMIT = 16L * 1024 * 1024
    private const val XMP_TAIL_LIMIT = 128L * 1024 * 1024
    private const val COPY_BUF_SIZE = 64 * 1024
    private const val META_HEAD_LIMIT = 1 * 1024 * 1024
    private const val META_TAIL_LIMIT = 4 * 1024 * 1024
    private const val CACHE_MAX_ENTRIES = 8192

    data class VideoMeta(val durationMs: Long, val width: Int, val height: Int)

    private data class CacheEntry(
        val isLive: Boolean,
        val videoOffset: Long,
        val presentationTimestampUs: Long = -1L
    )

    private data class ProbeResult(val offset: Long, val presentationTimestampUs: Long = -1L)

    private val cache = object : LinkedHashMap<String, CacheEntry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > CACHE_MAX_ENTRIES
    }

    fun clearCache() {
        synchronized(cache) { cache.clear() }
    }

    /** 判断路径对应文件是否为实况照片（带内存 LRU 缓存） */
    fun isMotionPhotoFile(path: String): Boolean {
        if (path.isEmpty() || isNonMotionExtension(path)) return false
        val f = File(path)
        return getOrProbe(f).isLive
    }

    /** 获取内嵌 MP4 起始偏移（> 0 有效，-1 表示未找到）；优先命中缓存 */
    fun findVideoOffset(f: File): Long = getOrProbe(f).videoOffset

    /** 获取 XMP 中记录的真实封面帧时间戳（ms），无有效值时返回 0 */
    fun findCoverTimestampMs(f: File): Long {
        val tsUs = getOrProbe(f).presentationTimestampUs
        return if (tsUs > 0L) tsUs / 1000L else 0L
    }

    private fun getOrProbe(f: File): CacheEntry {
        if (!f.isFile) return CacheEntry(false, -1L, -1L)
        val len = f.length()
        if (len < 64L) return CacheEntry(false, -1L, -1L)
        val key = "${f.absolutePath}|$len|${f.lastModified()}"
        synchronized(cache) {
            cache[key]?.let { return it }
        }
        val res = probeMotionInfo(f, len)
        val entry = CacheEntry(res.offset > 0L, res.offset, res.presentationTimestampUs)
        synchronized(cache) { cache[key] = entry }
        return entry
    }

    private fun isNonMotionExtension(path: String): Boolean {
        val dot = path.lastIndexOf('.')
        if (dot < 0 || dot >= path.length - 1) return false
        return when (path.substring(dot + 1).lowercase(Locale.ROOT)) {
            "png", "gif", "webp", "bmp", "svg", "ico", "tif", "tiff" -> true
            else -> false
        }
    }

    private fun probeMotionInfo(f: File, len: Long): ProbeResult {
        return try {
            RandomAccessFile(f, "r").use { raf ->
                val headLen = minOf(len, HEAD_WINDOW.toLong()).toInt()
                val head = ByteArray(headLen)
                raf.seek(0L)
                raf.readFully(head)

                val isJpeg = headLen >= 2 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()

                // 1. 头部 XMP 解析（Pixel / Android Motion Photo v1 & v2 / 小米 / 三星等）
                val xmpInfo = parseXmpMotionHint(head)
                if (xmpInfo.videoLength > 0L && xmpInfo.videoLength < len) {
                    val approx = len - xmpInfo.videoLength
                    val verified = verifyFtypNear(raf, len, approx)
                    if (verified > 0L) return ProbeResult(verified, xmpInfo.presentationTimestampUs)
                }

                // 2. 普通 JPEG 快判：无 XMP 实况标记且文件末尾为 FF D9（JPEG EOI）→ 不可能追加 MP4
                if (isJpeg && !xmpInfo.hasPositiveFlag) {
                    val endsWithEoi = if (headLen.toLong() == len) {
                        endsWithJpegEoi(head, headLen)
                    } else {
                        val tailCheck = ByteArray(16)
                        raf.seek(len - 16L)
                        raf.readFully(tailCheck)
                        endsWithJpegEoi(tailCheck, 16)
                    }
                    if (endsWithEoi) return ProbeResult(-1L, -1L)
                }

                // 3. 分块逆向扫描尾部 ftyp（不一次性分配 12MB 数组；有 XMP 确认时放宽扫描上限支持超大实况图）
                val limit = if (xmpInfo.hasPositiveFlag) minOf(len, XMP_TAIL_LIMIT) else minOf(len, DEFAULT_TAIL_LIMIT)
                ProbeResult(scanFtypReverseChunked(raf, len, limit), xmpInfo.presentationTimestampUs)
            }
        } catch (_: Throwable) {
            ProbeResult(-1L, -1L)
        }
    }

    internal data class XmpHint(
        val hasPositiveFlag: Boolean,
        val videoLength: Long,
        val presentationTimestampUs: Long = -1L
    )

    /** 在头部字节中查找 XMP MotionPhoto/MicroVideo 标记、内嵌视频长度与封面时间戳 */
    internal fun parseXmpMotionHint(head: ByteArray): XmpHint {
        val xmpStart = indexOfAscii(head, "<x:xmpmeta", 0)
            .let { if (it >= 0) it else indexOfAscii(head, "<rdf:RDF", 0) }
        if (xmpStart < 0) return XmpHint(false, -1L, -1L)
        val xmpEnd = indexOfAscii(head, "</x:xmpmeta>", xmpStart)
            .let { if (it >= 0) minOf(head.size, it + 12) else head.size }
        val xmp = String(head, xmpStart, xmpEnd - xmpStart, Charsets.ISO_8859_1)

        val motionPositive = containsFlagOne(xmp, "MotionPhoto")
        val microPositive = containsFlagOne(xmp, "MicroVideo")
        val hasPositive = motionPositive || microPositive

        // 优先尝试 MicroVideoOffset="123456"（v1）
        var videoLen = extractNumericAttr(xmp, "MicroVideoOffset")
        // 其次尝试 Container:Item 中与 video/mp4 配对的 Item:Length（v2，Pixel 9 等主力格式）
        if (videoLen <= 0L) {
            videoLen = extractMotionPhotoV2VideoLength(xmp)
        }
        val tsUs = extractTimestampUs(xmp, "MotionPhotoPresentationTimestampUs")
            .let { if (it >= 0L) it else extractTimestampUs(xmp, "MicroVideoPresentationTimestampUs") }
        return XmpHint(hasPositive || videoLen > 0L, videoLen, tsUs)
    }

    private fun containsFlagOne(xmp: String, name: String): Boolean {
        var pos = 0
        while (true) {
            val idx = xmp.indexOf(name, pos)
            if (idx < 0) return false
            val after = idx + name.length
            if (after < xmp.length) {
                val rest = xmp.substring(after, minOf(xmp.length, after + 12))
                // 匹配 ="1"、='1'、>1<，排除 MotionPhotoVersion="1" / MotionPhoto="0"
                if (rest.startsWith("=\"1\"") || rest.startsWith("='1'") || rest.startsWith(">1<")) {
                    return true
                }
            }
            pos = after
        }
    }

    private fun extractNumericAttr(xmp: String, attrName: String): Long {
        val idx = xmp.indexOf(attrName)
        if (idx < 0) return -1L
        var p = idx + attrName.length
        while (p < xmp.length && (xmp[p] == '=' || xmp[p] == '"' || xmp[p] == '\'' || xmp[p] == '>' || xmp[p] == ' ')) {
            p++
        }
        var value = 0L
        var digits = 0
        while (p < xmp.length && xmp[p] in '0'..'9') {
            value = value * 10 + (xmp[p] - '0')
            digits++
            p++
        }
        return if (digits > 0 && value > 64L) value else -1L
    }

    internal fun extractTimestampUs(xmp: String, attrName: String): Long {
        val idx = xmp.indexOf(attrName)
        if (idx < 0) return -1L
        var p = idx + attrName.length
        while (p < xmp.length && (xmp[p] == '=' || xmp[p] == '"' || xmp[p] == '\'' || xmp[p] == '>' || xmp[p] == ' ')) {
            p++
        }
        if (p < xmp.length && xmp[p] == '-') return -1L
        var value = 0L
        var digits = 0
        while (p < xmp.length && xmp[p] in '0'..'9') {
            value = value * 10 + (xmp[p] - '0')
            digits++
            p++
        }
        return if (digits > 0) value else -1L
    }

    private fun extractMotionPhotoV2VideoLength(xmp: String): Long {
        val mimeIdx = xmp.indexOf("video/mp4")
            .let { if (it >= 0) it else xmp.indexOf("video/quicktime") }
        if (mimeIdx < 0) return -1L
        // 取包含该 mime 的同一个 XML 元素（向前后找 < 与 >）
        val tagStart = xmp.lastIndexOf('<', mimeIdx).coerceAtLeast(0)
        val tagEnd = xmp.indexOf('>', mimeIdx).let { if (it >= 0) it else xmp.length }
        val tag = xmp.substring(tagStart, tagEnd)
        val len = extractNumericAttr(tag, "Length")
        if (len > 0L) return len
        // 某些 XMP 写成子元素 <Item:Length>12345</Item:Length>，向后在同一个 rdf:li 内查找
        val liEnd = xmp.indexOf("</rdf:li>", mimeIdx).let { if (it >= 0) it else minOf(xmp.length, mimeIdx + 300) }
        val liStart = xmp.lastIndexOf("<rdf:li", mimeIdx).coerceAtLeast(0)
        return extractNumericAttr(xmp.substring(liStart, liEnd), "Length")
    }

    private fun verifyFtypNear(raf: RandomAccessFile, fileLen: Long, approxOffset: Long): Long {
        val start = maxOf(1L, approxOffset - 64L)
        val end = minOf(fileLen, approxOffset + 64L)
        val winLen = (end - start).toInt()
        if (winLen < 16) return -1L
        val buf = ByteArray(winLen)
        raf.seek(start)
        raf.readFully(buf)
        val rel = findValidFtypReverse(buf, winLen, start)
        return if (rel >= 0) start + rel else -1L
    }

    private fun endsWithJpegEoi(buf: ByteArray, len: Int): Boolean {
        var i = len - 1
        while (i >= 1 && buf[i] == 0.toByte()) i--
        return i >= 1 && buf[i - 1] == 0xFF.toByte() && buf[i] == 0xD9.toByte()
    }

    private fun scanFtypReverseChunked(raf: RandomAccessFile, fileLen: Long, maxScanBytes: Long): Long {
        val stopPos = maxOf(1L, fileLen - maxScanBytes)
        var chunkEnd = fileLen
        val buf = ByteArray(CHUNK_SIZE + 16) // 16B 重叠防止 ftyp 跨块边界被切开
        while (chunkEnd > stopPos) {
            val chunkStart = maxOf(stopPos, chunkEnd - CHUNK_SIZE)
            val readLen = minOf(buf.size.toLong(), fileLen - chunkStart).toInt()
            raf.seek(chunkStart)
            raf.readFully(buf, 0, readLen)
            val rel = findValidFtypReverse(buf, readLen, chunkStart)
            if (rel >= 0) return chunkStart + rel
            chunkEnd = chunkStart
        }
        return -1L
    }

    /**
     * 在 buf[0..len) 内逆向查找合法的 MP4 ftyp box（[size:4]['f','t','y','p'][brand:4]）。
     * 要求：绝对偏移 > 0（排除普通 HEIC/AVIF 文件头）、size 在 16..512 且 4 字节对齐、brand 为可打印 ASCII。
     */
    internal fun findValidFtypReverse(buf: ByteArray, len: Int, baseOffset: Long): Int {
        var i = len - 12
        while (i >= 0) {
            if (buf[i + 4] == 'f'.code.toByte() && buf[i + 5] == 't'.code.toByte() &&
                buf[i + 6] == 'y'.code.toByte() && buf[i + 7] == 'p'.code.toByte()
            ) {
                if (baseOffset + i > 0L) {
                    val sz = readI32(buf, i)
                    if (sz in 16..512 && (sz and 3) == 0 && isPrintableAscii4(buf, i + 8)) {
                        return i
                    }
                }
            }
            i--
        }
        return -1
    }

    private fun isPrintableAscii4(b: ByteArray, o: Int): Boolean {
        for (k in 0 until 4) {
            val c = b[o + k].toInt() and 0xFF
            if (c < 0x20 || c > 0x7E) return false
        }
        return true
    }

    private fun indexOfAscii(haystack: ByteArray, needle: String, from: Int): Int {
        val nLen = needle.length
        val limit = haystack.size - nLen
        if (limit < from) return -1
        val first = needle[0].code.toByte()
        var i = from
        while (i <= limit) {
            if (haystack[i] == first) {
                var ok = true
                for (j in 1 until nLen) {
                    if (haystack[i + j] != needle[j].code.toByte()) {
                        ok = false; break
                    }
                }
                if (ok) return i
            }
            i++
        }
        return -1
    }

    // ==================== 流式拷贝与合成 ====================

    /** 流式拷贝 src[offset, offset + length) 到 dst，返回写入字节数；失败返回 -1 */
    fun streamCopyRange(src: File, offset: Long, length: Long, dst: File): Long {
        if (!src.isFile || offset < 0L || length <= 0L) return -1L
        return try {
            dst.parentFile?.mkdirs()
            val buf = ByteArray(COPY_BUF_SIZE)
            var remaining = length
            var total = 0L
            RandomAccessFile(src, "r").use { raf ->
                raf.seek(offset)
                FileOutputStream(dst).use { fos ->
                    while (remaining > 0L) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val n = raf.read(buf, 0, toRead)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        remaining -= n
                        total += n
                    }
                }
            }
            total
        } catch (_: Throwable) {
            -1L
        }
    }

    private val XMP_APP1_PREFIX = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)

    internal data class GainMapInfo(
        val length: Long,
        val padding: Long = 0L,
        val primaryPadding: Long = 0L,
        val hdrgmVersion: String? = null
    )

    internal fun extractGainMapInfo(xmp: String): GainMapInfo? {
        var searchPos = 0
        var gainMapLen = -1L
        var gainMapPad = 0L
        while (true) {
            val gmIdx = xmp.indexOf("GainMap", searchPos)
            if (gmIdx < 0) break
            val tagStart = xmp.lastIndexOf('<', gmIdx).coerceAtLeast(0)
            val tagEnd = xmp.indexOf('>', gmIdx).let { if (it >= 0) it else xmp.length }
            val tag = xmp.substring(tagStart, tagEnd)
            var len = extractNumericAttr(tag, "Length")
            var scope = tag
            if (len <= 0L) {
                val liStart = xmp.lastIndexOf("<rdf:li", gmIdx).coerceAtLeast(0)
                val liEnd = xmp.indexOf("</rdf:li>", gmIdx).let { if (it >= 0) it else minOf(xmp.length, gmIdx + 300) }
                scope = xmp.substring(liStart, liEnd)
                len = extractNumericAttr(scope, "Length")
            }
            if (len > 0L) {
                gainMapLen = len
                gainMapPad = extractTimestampUs(scope, "Padding").coerceAtLeast(0L)
                break
            }
            searchPos = gmIdx + 7
        }
        if (gainMapLen <= 0L) return null

        var primaryPad = 0L
        val pIdx = xmp.indexOf("Primary")
        if (pIdx >= 0) {
            val tagStart = xmp.lastIndexOf('<', pIdx).coerceAtLeast(0)
            val tagEnd = xmp.indexOf('>', pIdx).let { if (it >= 0) it else xmp.length }
            val tag = xmp.substring(tagStart, tagEnd)
            val scope = if (tag.contains("Padding")) tag else {
                val liStart = xmp.lastIndexOf("<rdf:li", pIdx).coerceAtLeast(0)
                val liEnd = xmp.indexOf("</rdf:li>", pIdx).let { if (it >= 0) it else minOf(xmp.length, pIdx + 300) }
                xmp.substring(liStart, liEnd)
            }
            primaryPad = extractTimestampUs(scope, "Padding").coerceAtLeast(0L)
        }

        val hdrgmVer = run {
            val vIdx = xmp.indexOf("hdrgm:Version")
            if (vIdx < 0) null else {
                var p = vIdx + "hdrgm:Version".length
                while (p < xmp.length && (xmp[p] == '=' || xmp[p] == '"' || xmp[p] == '\'' || xmp[p] == '>' || xmp[p] == ' ')) {
                    p++
                }
                val start = p
                while (p < xmp.length && xmp[p] != '"' && xmp[p] != '\'' && xmp[p] != '<' && xmp[p] != ' ' && xmp[p] != '>' && xmp[p] != '/') {
                    p++
                }
                xmp.substring(start, p).takeIf { it.isNotEmpty() }
            }
        }
        return GainMapInfo(gainMapLen, gainMapPad, primaryPad, hdrgmVer)
    }

    /** 构建标准 Google Motion Photo 1.0 的 APP1 XMP 段（可选保留 Ultra HDR GainMap 与真实封面时间戳） */
    internal fun buildMotionPhotoXmpSegment(
        videoLength: Long,
        presentationTimestampUs: Long = -1L,
        gainMap: GainMapInfo? = null
    ): ByteArray {
        val hdrgmNs = if (gainMap != null) " xmlns:hdrgm=\"http://ns.google.com/photos/1.0/hdrgainmap/\"" else ""
        val hdrgmVer = if (gainMap?.hdrgmVersion != null) " hdrgm:Version=\"${gainMap.hdrgmVersion}\"" else ""
        val primaryPadAttr = if (gainMap != null && gainMap.primaryPadding > 0L) " Item:Padding=\"${gainMap.primaryPadding}\"" else ""
        val gainMapItem = if (gainMap != null) {
            val gmPadAttr = if (gainMap.padding > 0L) " Item:Padding=\"${gainMap.padding}\"" else ""
            "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"GainMap\" Item:Length=\"${gainMap.length}\"$gmPadAttr/></rdf:li>"
        } else ""

        val xmp = "<?xpacket begin=\"\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>" +
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Adobe XMP Core 5.1.0-jc003\">" +
            "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description rdf:about=\"\"" +
            " xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"" +
            " xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"" +
            " xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"" +
            hdrgmNs + hdrgmVer +
            " GCamera:MotionPhoto=\"1\"" +
            " GCamera:MotionPhotoVersion=\"1\"" +
            " GCamera:MotionPhotoPresentationTimestampUs=\"$presentationTimestampUs\">" +
            "<Container:Directory><rdf:Seq>" +
            "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\"$primaryPadAttr/></rdf:li>" +
            gainMapItem +
            "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" Item:Length=\"$videoLength\" Item:Padding=\"0\"/></rdf:li>" +
            "</rdf:Seq></Container:Directory>" +
            "</rdf:Description></rdf:RDF></x:xmpmeta>" +
            "<?xpacket end=\"w\"?>"
        val xmpBytes = xmp.toByteArray(Charsets.UTF_8)
        val segLen = 2 + XMP_APP1_PREFIX.size + xmpBytes.size
        val out = ByteArray(2 + segLen)
        out[0] = 0xFF.toByte()
        out[1] = 0xE1.toByte()
        out[2] = ((segLen ushr 8) and 0xFF).toByte()
        out[3] = (segLen and 0xFF).toByte()
        System.arraycopy(XMP_APP1_PREFIX, 0, out, 4, XMP_APP1_PREFIX.size)
        System.arraycopy(xmpBytes, 0, out, 4 + XMP_APP1_PREFIX.size, xmpBytes.size)
        return out
    }

    /** 流式拼接 imgFile[0..imgLen)（注入标准 Google Motion Photo XMP，兼容 Ultra HDR GainMap & APP2 MPF 偏移）+ videoFile 到 dst */
    fun streamConcat(
        imgFile: File,
        imgLen: Long,
        videoFile: File,
        videoOffset: Long,
        dst: File,
        presentationTimestampUs: Long = -1L
    ): Boolean {
        if (!imgFile.isFile || !videoFile.isFile || imgLen <= 2L) return false
        val videoLen = videoFile.length() - videoOffset
        if (videoLen <= 0L) return false
        return try {
            dst.parentFile?.mkdirs()
            val buf = ByteArray(COPY_BUF_SIZE)
            FileOutputStream(dst).use { fos ->
                RandomAccessFile(imgFile, "r").use { raf ->
                    // 校验 JPEG SOI (FF D8)
                    val soi = ByteArray(2)
                    raf.readFully(soi)
                    val isJpeg = soi[0] == 0xFF.toByte() && soi[1] == 0xD8.toByte()

                    // 只读预扫 JPEG 头部 XMP：提取 Ultra HDR GainMap 信息与原封面时间戳
                    var detectedGainMap: GainMapInfo? = null
                    var detectedTsUs = -1L
                    if (isJpeg) {
                        var scanPos = 2L
                        while (scanPos + 4L <= imgLen) {
                            raf.seek(scanPos)
                            if (raf.read() != 0xFF) break
                            var marker = raf.read()
                            while (marker == 0xFF && scanPos + 2L < imgLen) {
                                scanPos++
                                marker = raf.read()
                            }
                            if (marker == -1 || marker == 0xDA || marker == 0xD9 || marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD7) {
                                break
                            }
                            val lenHi = raf.read()
                            val lenLo = raf.read()
                            if (lenHi == -1 || lenLo == -1) break
                            val segLen = (lenHi shl 8) or lenLo
                            val totalSeg = 2L + segLen.toLong()
                            if (segLen < 2 || scanPos + totalSeg > imgLen) break
                            if (marker == 0xE1 && segLen > 2 + XMP_APP1_PREFIX.size) {
                                val probeLen = minOf(segLen - 2, HEAD_WINDOW)
                                val probe = ByteArray(probeLen)
                                raf.readFully(probe)
                                if (startsWithBytes(probe, XMP_APP1_PREFIX)) {
                                    val xmpStr = String(probe, XMP_APP1_PREFIX.size, probeLen - XMP_APP1_PREFIX.size, Charsets.UTF_8)
                                    if (detectedGainMap == null) {
                                        val gm = extractGainMapInfo(xmpStr)
                                        if (gm != null && gm.length < imgLen) {
                                            detectedGainMap = gm
                                        }
                                    }
                                    if (detectedTsUs < 0L) {
                                        val ts = extractTimestampUs(xmpStr, "MotionPhotoPresentationTimestampUs")
                                            .let { if (it >= 0L) it else extractTimestampUs(xmpStr, "MicroVideoPresentationTimestampUs") }
                                        if (ts >= 0L) detectedTsUs = ts
                                    }
                                }
                            }
                            scanPos += totalSeg
                        }
                    }

                    val effectiveTsUs = if (presentationTimestampUs >= 0L) presentationTimestampUs else detectedTsUs
                    val xmpSeg = buildMotionPhotoXmpSegment(videoLen, effectiveTsUs, detectedGainMap)

                    fos.write(soi)
                    var pos = 2L
                    var xmpWritten = false
                    var seenApp2Mpf = false
                    if (isJpeg) {
                        // 遍历 JPEG 头部段：保留 APP0/Exif；新 XMP 始终写在 APP2 MPF 之前；
                        // 若 APP2 MPF 之后出现旧 MotionPhoto XMP，用等长 COM 段原地占位，确保 MPF 相对偏移不变。
                        while (pos + 4L <= imgLen) {
                            raf.seek(pos)
                            val b0 = raf.read()
                            if (b0 != 0xFF) break
                            var marker = raf.read()
                            while (marker == 0xFF && pos + 2L < imgLen) {
                                pos++
                                marker = raf.read()
                            }
                            if (marker == -1 || marker == 0xDA || marker == 0xD9 || marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD7) {
                                break
                            }
                            val lenHi = raf.read()
                            val lenLo = raf.read()
                            if (lenHi == -1 || lenLo == -1) break
                            val segLen = (lenHi shl 8) or lenLo
                            val totalSeg = 2L + segLen.toLong()
                            if (segLen < 2 || pos + totalSeg > imgLen) break

                            val isApp0 = marker == 0xE0
                            var isOldMotionXmp = false
                            var isExif = false
                            var isMpf = false
                            if (marker == 0xE1 && segLen > 8) {
                                val probeLen = minOf(segLen - 2, 16384)
                                val probe = ByteArray(probeLen)
                                raf.readFully(probe)
                                if (probeLen >= 6 && probe[0] == 'E'.code.toByte() && probe[1] == 'x'.code.toByte() &&
                                    probe[2] == 'i'.code.toByte() && probe[3] == 'f'.code.toByte() &&
                                    probe[4] == 0.toByte() && probe[5] == 0.toByte()
                                ) {
                                    isExif = true
                                } else if (startsWithBytes(probe, XMP_APP1_PREFIX)) {
                                    val xmlStr = String(probe, XMP_APP1_PREFIX.size, probeLen - XMP_APP1_PREFIX.size, Charsets.UTF_8)
                                    if (xmlStr.contains("MotionPhoto") || xmlStr.contains("MicroVideo") || xmlStr.contains("Container:Directory")) {
                                        isOldMotionXmp = true
                                    }
                                }
                            } else if (marker == 0xE2 && segLen >= 6) {
                                val mpfSig = ByteArray(4)
                                raf.readFully(mpfSig)
                                isMpf = mpfSig[0] == 'M'.code.toByte() && mpfSig[1] == 'P'.code.toByte() &&
                                    mpfSig[2] == 'F'.code.toByte() && mpfSig[3] == 0.toByte()
                            }

                            if (!isApp0 && !isExif && !xmpWritten) {
                                fos.write(xmpSeg)
                                xmpWritten = true
                            }
                            if (isOldMotionXmp) {
                                if (seenApp2Mpf) {
                                    // 等长 COM 填充以维持 APP2 MPF 到 GainMap 的相对偏移
                                    fos.write(0xFF)
                                    fos.write(0xFE)
                                    fos.write((segLen ushr 8) and 0xFF)
                                    fos.write(segLen and 0xFF)
                                    var remPad = segLen - 2
                                    val spaces = ByteArray(minOf(remPad, 4096)) { 0x20.toByte() }
                                    while (remPad > 0) {
                                        val chunk = minOf(remPad, spaces.size)
                                        fos.write(spaces, 0, chunk)
                                        remPad -= chunk
                                    }
                                }
                            } else {
                                raf.seek(pos)
                                var remSeg = totalSeg
                                while (remSeg > 0L) {
                                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), remSeg).toInt())
                                    if (n <= 0) break
                                    fos.write(buf, 0, n)
                                    remSeg -= n
                                }
                            }
                            if (isMpf) seenApp2Mpf = true
                            pos += totalSeg
                        }
                        if (!xmpWritten) {
                            fos.write(xmpSeg)
                        }
                    }
                    // 流式拷贝剩余 JPEG 图像数据 [pos, imgLen)
                    raf.seek(pos)
                    var rem = imgLen - pos
                    while (rem > 0L) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        rem -= n
                    }
                }
                // 流式追加 MP4 视频数据
                RandomAccessFile(videoFile, "r").use { raf ->
                    raf.seek(videoOffset)
                    while (true) {
                        val n = raf.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun startsWithBytes(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) {
            if (data[i] != prefix[i]) return false
        }
        return true
    }

    fun isJpegFile(f: File): Boolean {
        if (!f.isFile || f.length() < 4L) return false
        return try {
            val h = ByteArray(2)
            RandomAccessFile(f, "r").use { it.readFully(h) }
            h[0] == 0xFF.toByte() && h[1] == 0xD8.toByte()
        } catch (_: Throwable) {
            false
        }
    }

    // ==================== MP4 元数据解析（有限头尾读取，不整文件加载） ====================

    fun parseVideoMeta(videoFile: File): VideoMeta {
        if (!videoFile.isFile) return VideoMeta(0L, 0, 0)
        val len = videoFile.length()
        if (len < 32L) return VideoMeta(0L, 0, 0)
        return try {
            RandomAccessFile(videoFile, "r").use { raf ->
                val headLen = minOf(len, META_HEAD_LIMIT.toLong()).toInt()
                val head = ByteArray(headLen)
                raf.seek(0L)
                raf.readFully(head)
                var dur = parseMvhdDurationMs(head)
                var size = parseTkhdSize(head)
                if ((dur <= 0L || size.first <= 0) && len > headLen) {
                    val tailLen = minOf(len, META_TAIL_LIMIT.toLong()).toInt()
                    val tail = ByteArray(tailLen)
                    raf.seek(len - tailLen)
                    raf.readFully(tail)
                    if (dur <= 0L) dur = parseMvhdDurationMs(tail)
                    if (size.first <= 0) size = parseTkhdSize(tail)
                }
                VideoMeta(dur, size.first, size.second)
            }
        } catch (_: Throwable) {
            VideoMeta(0L, 0, 0)
        }
    }

    internal fun parseMvhdDurationMs(data: ByteArray): Long {
        return try {
            var i = 4
            val end = data.size - 32
            while (i < end) {
                if (data[i] == 'm'.code.toByte() && data[i + 1] == 'v'.code.toByte() &&
                    data[i + 2] == 'h'.code.toByte() && data[i + 3] == 'd'.code.toByte()
                ) {
                    val boxSize = readI32(data, i - 4)
                    if (boxSize in 80..4096) {
                        val p = i + 4
                        val dur = if (data[p].toInt() == 1 && p + 32 <= data.size) {
                            val ts = readI32(data, p + 20)
                            val du = readI64(data, p + 24)
                            if (ts > 0) du * 1000L / ts else 0L
                        } else if (p + 20 <= data.size) {
                            val ts = readI32(data, p + 12)
                            val du = readI32(data, p + 16).toLong() and 0xFFFFFFFFL
                            if (ts > 0) du * 1000L / ts else 0L
                        } else 0L
                        if (dur > 0L) return dur
                    }
                }
                i++
            }
            0L
        } catch (_: Throwable) {
            0L
        }
    }

    internal fun parseTkhdSize(data: ByteArray): Pair<Int, Int> {
        return try {
            var i = 4
            val end = data.size - 84
            while (i < end) {
                if (data[i] == 't'.code.toByte() && data[i + 1] == 'k'.code.toByte() &&
                    data[i + 2] == 'h'.code.toByte() && data[i + 3] == 'd'.code.toByte()
                ) {
                    val boxSize = readI32(data, i - 4)
                    if (boxSize in 80..4096) {
                        val p = i + 4
                        val off = if (data[p].toInt() == 1) 88 else 76
                        if (p + off + 8 <= data.size) {
                            val w = ((readI32(data, p + off).toLong() and 0xFFFFFFFFL) ushr 16).toInt()
                            val h = ((readI32(data, p + off + 4).toLong() and 0xFFFFFFFFL) ushr 16).toInt()
                            if (w in 2..19200 && h in 2..19200) return w to h
                        }
                    }
                }
                i++
            }
            0 to 0
        } catch (_: Throwable) {
            0 to 0
        }
    }

    private fun readI32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun readI64(b: ByteArray, o: Int): Long {
        var v = 0L
        for (k in 0 until 8) v = (v shl 8) or (b[o + k].toLong() and 0xFF)
        return v
    }
}
