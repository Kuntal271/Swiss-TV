package com.swissdark.launcher.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.PorterDuff
import android.os.FileObserver
import android.util.Log
import android.util.LruCache
import com.swissdark.launcher.core.perf.Sections
import com.swissdark.launcher.core.perf.traced
import com.swissdark.launcher.domain.PreparedWallpaper
import com.swissdark.launcher.domain.TimeSlot
import com.swissdark.launcher.domain.Wallpaper
import com.swissdark.launcher.domain.WallpaperScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * A wallpaper for each of the four times of day, from <external files>/wallpapers and /photos.
 * The next one is prepared five minutes early: decoded at 1920 × 1080 with the dimming already
 * in it, as a HARDWARE bitmap.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WallpaperSchedulerImpl(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsStore,
) : WallpaperScheduler {
    private val decodeThread = Dispatchers.IO.limitedParallelism(1)
    private val dirs = listOfNotNull(context.getExternalFilesDir("wallpapers"), context.getExternalFilesDir("photos"))
    private val rawFile = File(context.filesDir, "wallpaper.current.v2.raw")
    private val thumbs = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    private val _catalog = MutableStateFlow(scan())
    override val catalog: StateFlow<List<Wallpaper>> = _catalog
    private val _current = MutableStateFlow(readRaw() ?: PreparedWallpaper(slotFor(LocalTime.now()), null, null, 0f))
    override val current: StateFlow<PreparedWallpaper> = _current
    private var next: PreparedWallpaper? = null
    private var loop: Job? = null
    private var pending: Job? = null

    /** Files can be pushed while the app is running. */
    private val watchers = dirs.map { d ->
        object : FileObserver(d, CLOSE_WRITE or MOVED_TO or DELETE) {
            override fun onEvent(event: Int, path: String?) {
                pending?.cancel()
                pending = scope.launch {
                    delay(1_000)
                    refresh()
                }
            }
        }
    }

    override fun slotFor(time: LocalTime): TimeSlot = TimeSlot.at(time)

    fun start() {
        watchers.forEach { it.startWatching() }
        _catalog.value = scan()
        scope.launch(decodeThread) {
            val slot = slotFor(LocalTime.now())
            val (wallpaper, dim) = wanted(slot)
            val cur = _current.value
            if (cur.bitmap == null || cur.wallpaper?.id != wallpaper?.id || cur.dim != dim || cur.slot != slot) prepare(slot)?.let(::publish)
        }
        loop?.cancel()
        loop = scope.launch { schedule() }
        scheduleAlarm()
    }

    /** For when the files or the settings changed. */
    fun refresh() {
        _catalog.value = scan()
        scope.launch(decodeThread) {
            prepare(slotFor(LocalTime.now()))?.let(::publish)
            next = null
        }
    }

    /** Called by the alarm. */
    fun prepareNext() {
        scope.launch(decodeThread) {
            val nb = nextBoundary(LocalDateTime.now())
            next = prepare(slotFor(nb.toLocalTime()))
        }
    }

    private suspend fun schedule() {
        while (true) {
            val now = LocalDateTime.now()
            val boundary = nextBoundary(now)
            val untilPrep = millisBetween(now, boundary) - EARLY_MS
            if (untilPrep > 0) delay(untilPrep)
            val upcoming = withContext(decodeThread) { next ?: prepare(slotFor(boundary.toLocalTime())) }
            val wait = millisBetween(LocalDateTime.now(), boundary)
            if (wait > 0) delay(wait)
            upcoming?.let(::publish)
            next = null
            scheduleAlarm()
        }
    }

    private fun publish(p: PreparedWallpaper) {
        _current.value = p
        if (p.bitmap != null) scope.launch(decodeThread) { writeRaw(p) }
    }

    private fun wanted(slot: TimeSlot): Pair<Wallpaper?, Float> {
        val s = settings.settings.value
        val id = s.wallpaperBySlot[slot.name]
        val cat = _catalog.value
        val wp = cat.firstOrNull { it.id == id } ?: cat.firstOrNull()
        return wp to (s.dimBySlot[slot.name] ?: 0.45f)
    }

    private fun prepare(slot: TimeSlot): PreparedWallpaper? = traced(Sections.WALLPAPER_DECODE) {
        val (wp, dim) = wanted(slot)
        if (wp == null) return@traced PreparedWallpaper(slot, null, null, dim)
        val sw = decode(File(wp.file), 1920, 1080, dim) ?: return@traced null
        PreparedWallpaper(slot, wp, toHardware(sw), dim)
    }

    /** Recycles [sw], unless it could not be copied. */
    private fun toHardware(sw: Bitmap): Bitmap {
        val hw = sw.copy(Bitmap.Config.HARDWARE, false) ?: return sw
        sw.recycle()
        return hw
    }

    private fun decode(file: File, w: Int, h: Int, dim: Float): Bitmap? = try {
        val src = ImageDecoder.createSource(file)
        ImageDecoder.decodeBitmap(src) { dec, info, _ ->
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            dec.isMutableRequired = dim > 0f
            val s = maxOf(w.toFloat() / info.size.width, h.toFloat() / info.size.height)
            dec.setTargetSize((info.size.width * s).toInt().coerceAtLeast(1), (info.size.height * s).toInt().coerceAtLeast(1))
        }.let { b ->
            val cropped = if (b.width != w || b.height != h) {
                val x = ((b.width - w) / 2).coerceAtLeast(0); val y = ((b.height - h) / 2).coerceAtLeast(0)
                Bitmap.createBitmap(b, x, y, minOf(w, b.width), minOf(h, b.height)).also { if (it !== b) b.recycle() }
            } else b
            val out = if (cropped.isMutable) cropped else cropped.copy(Bitmap.Config.ARGB_8888, true).also { cropped.recycle() }
            if (dim > 0f) {
                Canvas(out).drawColor(Color.argb((dim * 255).toInt(), 0, 0, 0), PorterDuff.Mode.SRC_OVER)
            }
            out
        }
    } catch (e: Exception) {
        Log.w("Wallpapers", "decode ${file.name} failed", e)
        null
    }

    /** Keeps the prepared pixels, so that the first frame of a cold start needs no decoding. */
    private fun writeRaw(p: PreparedWallpaper) {
        val b = p.bitmap ?: return
        val sw = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
        val header = "${p.slot.name}|${p.wallpaper?.id}|${p.dim}|${sw.width}|${sw.height}".toByteArray()
        val tmp = File(rawFile.parentFile, rawFile.name + ".tmp")
        RandomAccessFile(tmp, "rw").use { raf ->
            raf.setLength(0)
            raf.writeInt(header.size)
            raf.write(header)
            val buf = ByteBuffer.allocate(sw.byteCount)
            sw.copyPixelsToBuffer(buf)
            buf.flip()
            raf.channel.write(buf)
        }
        if (sw !== b) sw.recycle()
        tmp.renameTo(rawFile)
    }

    private fun readRaw(): PreparedWallpaper? {
        if (!rawFile.exists()) return null
        return try {
            RandomAccessFile(rawFile, "r").use { raf ->
                val hl = raf.readInt()
                val hb = ByteArray(hl)
                raf.readFully(hb)
                val parts = String(hb).split('|')
                val slot = TimeSlot.valueOf(parts[0])
                if (slot != slotFor(LocalTime.now())) return null
                val w = parts[3].toInt(); val h = parts[4].toInt()
                val map = raf.channel.map(FileChannel.MapMode.READ_ONLY, (4 + hl).toLong(), raf.length() - 4 - hl)
                val sw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                sw.copyPixelsFromBuffer(map)
                val wp = _catalog.value.firstOrNull { it.id == parts[1] }
                PreparedWallpaper(slot, wp, toHardware(sw), parts[2].toFloat())
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun scan(): List<Wallpaper> = dirs.flatMap { d ->
        d.listFiles { f -> f.isFile && f.extension.lowercase() in setOf("webp", "jpg", "jpeg", "png") }.orEmpty().sortedBy { it.name }.map {
            val id = it.nameWithoutExtension
            val is4k = !id.startsWith("photo") && d.name == "wallpapers"
            Wallpaper(id, nameOf(id), it.absolutePath, is4k)
        }
    }

    /** At most [THUMB_W] × [THUMB_H], which is how large the copy in cacheDir is. */
    override fun loadThumbnail(wallpaper: Wallpaper, width: Int, height: Int): Bitmap? {
        val w = width.coerceIn(1, THUMB_W); val h = height.coerceIn(1, THUMB_H)
        val key = "${wallpaper.id}@${w}x$h"
        thumbs.get(key)?.let { return it }
        val small = smallThumb(wallpaper) ?: return null
        return decode(small, w, h, 0f)?.let(::toHardware)?.also { thumbs.put(key, it) }
    }

    private val thumbDir = File(context.cacheDir, "thumbs")

    /** A small JPEG of [wp], made on first use; one 4K original is decoded at a time. */
    private fun smallThumb(wp: Wallpaper): File? {
        val src = File(wp.file)
        val f = File(thumbDir, "${wp.id}_${src.length()}_${src.lastModified()}.jpg")
        if (f.exists()) return f
        synchronized(thumbDir) {
            if (f.exists()) return f
            val b = decode(src, THUMB_W, THUMB_H, 0f) ?: return null
            return try {
                thumbDir.mkdirs()
                thumbDir.listFiles { x -> x.name.startsWith(wp.id + "_") }?.forEach { it.delete() }
                val tmp = File(thumbDir, f.name + ".tmp")
                tmp.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                if (tmp.renameTo(f)) f else src
            } catch (e: Exception) {
                Log.w("Wallpapers", "thumb ${wp.id} failed", e)
                src
            } finally {
                b.recycle()
            }
        }
    }

    override fun loadUndimmed(): Bitmap? {
        val (wp, _) = wanted(slotFor(LocalTime.now()))
        val f = wp?.file ?: return null
        return decode(File(f), 1920, 1080, 0f)?.let(::toHardware)
    }

    fun trim() = thumbs.evictAll()

    /** Has the next wallpaper prepared in time even when the process is gone. */
    private fun scheduleAlarm() {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val boundary = nextBoundary(LocalDateTime.now())
        val at = boundary.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() - EARLY_MS
        val pi = PendingIntent.getBroadcast(
            context, 7, Intent(ACTION_PREPARE).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        am.setWindow(AlarmManager.RTC, at, 2 * 60_000L, pi)
    }

    companion object {
        const val ACTION_PREPARE = "com.swissdark.launcher.PREPARE_WALLPAPER"
        private const val EARLY_MS = 5 * 60_000L
        private const val THUMB_W = 384
        private const val THUMB_H = 216
        private val boundaries = intArrayOf(6, 12, 18, 23)

        fun nextBoundary(now: LocalDateTime): LocalDateTime {
            for (h in boundaries) {
                val b = now.toLocalDate().atTime(h, 0)
                if (b.isAfter(now)) return b
            }
            return now.toLocalDate().plusDays(1).atTime(6, 0)
        }

        private fun millisBetween(a: LocalDateTime, b: LocalDateTime) = Duration.between(a, b).toMillis()

        fun nameOf(id: String): String = id.replace('_', ' ').replace('-', ' ').trim()
            .replaceFirstChar { it.uppercase() }
            .replace("Milky way", "Milky Way")
            .replace("Alpine milky way", "Alpine Milky Way")
    }
}
