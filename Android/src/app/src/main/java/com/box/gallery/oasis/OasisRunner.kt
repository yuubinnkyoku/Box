/*
 * Box W6: runs the bundled Oasis CLI as a child process.
 *
 * The CLI ships as liboasis_cli.so in the APK lib directory, because an app may
 * exec only from there. The HTP skel goes to filesDir, because FastRPC cannot
 * open a library that lives inside the APK (error 0x80000406).
 */

package com.box.gallery.oasis

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.io.File
import java.io.RandomAccessFile

class OasisRunner private constructor(private val ctx: Context) {

  companion object {
    private const val TAG = "BoxOasis"

    @Volatile private var shared: OasisRunner? = null

    /** One runner per process: the service starts the run and the screen reads it. */
    fun instance(ctx: Context): OasisRunner =
      shared
        ?: synchronized(this) { shared ?: OasisRunner(ctx.applicationContext).also { shared = it } }

    /** Frame dump shape, (C, H, W) float32, as the CLI writes it. */
    const val FRAME_C = 3
    const val FRAME_H = 360
    const val FRAME_W = 640
    private const val FRAME_FLOATS = FRAME_C * FRAME_H * FRAME_W

    /** Guards from the W5 and inkling2 rules. */
    const val MEM_NEED_KB = 7L * 1024 * 1024
    const val SWAP_LIMIT_KB = 1536L * 1024

    /** One line per forward: "progress f01/07 s003/100   8031.4 ms". */
    private val PROGRESS = Regex("^progress f(\\d+)/(\\d+) s(\\d+)/(\\d+)\\s+([0-9.]+) ms")

    const val SEED = 1234

    fun assetName(name: String): String = "oasis/$name"
  }

  val root = File(ctx.filesDir, "oasis")
  val inputDir = File(root, "inputs")
  val refDir = File(root, "ref")
  val frameDir = File(root, "frames")
  val skelDir = File(root, "htp")
  val logFile = File(ctx.filesDir, "oasis_native.log")
  val ditFile = File(root, "models/oasis-dit-f32.gguf")
  val vaeFile = File(root, "models/oasis-vae-f32.gguf")

  /** Where adb puts the weights. They are read once from here and kept in internal storage. */
  val deployedDit = File(ctx.getExternalFilesDir(null), "oasis/oasis-dit-f32.gguf")
  val deployedVae = File(ctx.getExternalFilesDir(null), "oasis/oasis-vae-f32.gguf")

  /** Copy of the log and the frames, where adb can read them without run-as. */
  val mirrorDir = File(ctx.getExternalFilesDir(null), "oasis-out")

  private var proc: Process? = null

  val isRunning: Boolean
    get() = proc?.isAlive == true

  /** Copies the inputs and the skel out of the APK. Returns null on success, else the reason. */
  fun prepare(): String? {
    inputDir.mkdirs()
    refDir.mkdirs()
    frameDir.mkdirs()
    skelDir.mkdirs()

    copyAsset("actions.bin", File(inputDir, "actions.bin"), 800L)
    copyAsset("latent_f00.bin", File(inputDir, "latent_f00.bin"), 36864L)
    for (i in 0..2) {
      copyAsset(
        String.format("ref/frame_f%02d.bin", i),
        File(refDir, String.format("frame_f%02d.bin", i)),
        FRAME_FLOATS * 4L,
      )
    }
    copyAsset("libggml-htp-v81.so", File(skelDir, "libggml-htp-v81.so"), 1094792L)

    // The weights are copied into internal storage once. Read through the sdcard mount they go
    // through FUSE, and every forward that has to fault a page back in pays for it.
    for ((dest, src) in listOf(ditFile to deployedDit, vaeFile to deployedVae)) {
      if (dest.isFile && dest.length() == src.length()) {
        continue
      }
      if (!src.isFile || src.length() == 0L) {
        return "missing ${src.absolutePath}"
      }
      dest.parentFile?.mkdirs()
      val started = System.currentTimeMillis()
      src.inputStream().use { input -> dest.outputStream().use { output -> input.copyTo(output, 1 shl 23) } }
      Log.d(TAG, "copied ${src.name} in ${System.currentTimeMillis() - started} ms")
    }
    return null
  }

  private fun copyAsset(name: String, dest: File, expect: Long) {
    if (dest.isFile && dest.length() == expect) {
      return
    }
    ctx.assets.open(assetName(name)).use { input ->
      dest.outputStream().use { output -> input.copyTo(output) }
    }
    Log.d(TAG, "asset $name -> ${dest.absolutePath} ${dest.length()} bytes")
  }

  fun start(frames: Int, steps: Int): String? {
    if (isRunning) {
      return "already running"
    }
    prepare()?.let {
      return it
    }
    val bin = File(ctx.applicationInfo.nativeLibraryDir, "liboasis_cli.so")
    if (!bin.isFile || !bin.canExecute()) {
      return "not executable: ${bin.absolutePath}"
    }
    frameDir.listFiles()?.forEach { it.delete() }
    logFile.delete()

    val cmd =
      listOf(
        bin.absolutePath,
        "--model",
        ditFile.absolutePath,
        "--vae",
        vaeFile.absolutePath,
        "--dit-parity",
        inputDir.absolutePath,
        "--rollout",
        "--frames",
        frames.toString(),
        "--steps",
        steps.toString(),
        "--seed",
        SEED.toString(),
        "--rel",
        "3e-4",
        "--cos",
        "0.999999",
        "--frame-dir",
        frameDir.absolutePath,
        "--frame-ref",
        refDir.absolutePath,
        "--progress",
        "--frame-stream",
      )
    val pb = ProcessBuilder(cmd)
    pb.directory(root)
    pb.redirectErrorStream(true)
    pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
    val env = pb.environment()
    // The W5 task D f32 arm plus the W7 shared activation buffer. One difference changes the hash.
    env["ADSP_LIBRARY_PATH"] = skelDir.absolutePath
    env["GGML_OASIS_HTP_MM"] = "1"
    env["GGML_OASIS_CPU_POOL"] = "1"
    env["OASIS_THREADS"] = "8"
    // W7.1: activations in the HTP host buffer, so a backend switch copies nothing. The CLI
    // refuses the pair when the hexagon backend does not offer the buffer type.
    env["GGML_OASIS_HTP_SHARED"] = "1"
    env["GGML_HEXAGON_HOSTBUF"] = "1"
    // The app process gets libcdsprpc.so through uses-native-library, which a child process does
    // not inherit. The loader finds it by path instead, and the preload covers a namespace that
    // ignores LD_LIBRARY_PATH.
    env["LD_LIBRARY_PATH"] = "/vendor/lib64:/system/lib64"
    env["LD_PRELOAD"] = "/vendor/lib64/libcdsprpc.so"
    Log.d(TAG, "start ${cmd.joinToString(" ")}")
    proc = pb.start()
    return null
  }

  fun stop() {
    val p = proc ?: return
    Log.d(TAG, "stop pid ${p.pid()}")
    p.destroyForcibly()
    proc = null
  }

  fun exitCode(): Int? = if (proc == null) null else proc?.takeIf { !it.isAlive }?.exitValue()

  /** Last progress line in the log, or null while the model loads. */
  fun lastProgress(): String? {
    val tail = tailLines(400)
    for (line in tail.asReversed()) {
      val m = PROGRESS.find(line)
      if (m != null) {
        val (f, fm, s, sm, ms) = m.destructured
        return "frame ${f.trimStart('0')}/$fm  step ${s.trimStart('0')}/$sm  $ms ms/forward"
      }
    }
    return null
  }

  fun finished(): Pair<Boolean, String>? {
    val tail = tailLines(60)
    for (line in tail.asReversed()) {
      if (line.startsWith("PASS:")) {
        return true to line.trim()
      }
      if (line.startsWith("FAIL:")) {
        return false to line.trim()
      }
    }
    return null
  }

  private fun tailLines(max: Int): List<String> {
    if (!logFile.isFile) {
      return emptyList()
    }
    val lines = ArrayDeque<String>()
    RandomAccessFile(logFile, "r").use { rf ->
      val len = rf.length()
      val start = maxOf(0L, len - 64 * 1024)
      val buf = ByteArray((len - start).toInt())
      rf.seek(start)
      rf.readFully(buf)
      for (line in String(buf, Charsets.UTF_8).split('\n')) {
        val t = line.trim()
        if (t.isNotEmpty()) {
          lines.addLast(t)
          if (lines.size > max) {
            lines.removeFirst()
          }
        }
      }
    }
    return lines.toList()
  }

  fun memAvailableKb(): Long {
    return try {
      File("/proc/meminfo").readLines().first { it.startsWith("MemAvailable") }.split(Regex("\\s+"))[1].toLong()
    } catch (_: Exception) {
      -1L
    }
  }

  fun selfSwapKb(): Long {
    return try {
      File("/proc/self/status").readLines().first { it.startsWith("VmSwap:") }.split(Regex("\\s+"))[1].toLong()
    } catch (_: Exception) {
      -1L
    }
  }

  /** Converts every frame dump that has no PNG yet. Returns the PNG sorted by frame index. */
  fun convertNewFrames(): List<File> {
    val done = HashSet<String>()
    frameDir.listFiles { f -> f.name.endsWith(".png") }?.forEach { done.add(it.nameWithoutExtension) }
    val out = ArrayList<File>()
    val bins =
      frameDir.listFiles { f -> f.name.startsWith("frame_") && f.name.endsWith(".bin") }?.sortedBy { it.name }
        ?: return out
    for (bin in bins) {
      if (done.contains(bin.nameWithoutExtension)) {
        continue
      }
      try {
        frameBitmap(bin)?.let { bmp ->
          val png = File(frameDir, bin.nameWithoutExtension + ".png")
          png.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
          out.add(png)
        }
      } catch (e: Exception) {
        Log.w(TAG, "frame ${bin.name}: $e")
      }
    }
    return out
  }

  /** Keeps the external copy current, so adb can read the log and the frames directly. */
  fun mirror() {
    mirrorDir.mkdirs()
    val logCopy = File(mirrorDir, "oasis_native.log")
    if (logFile.isFile && (!logCopy.isFile || logCopy.length() != logFile.length())) {
      logFile.copyTo(logCopy, overwrite = true)
    }
    val names = frameDir.list()?.toList() ?: return
    for (name in names) {
      if (!name.startsWith("frame_")) {
        continue
      }
      val src = File(frameDir, name)
      val dst = File(mirrorDir, name)
      // Compare the time, not the size: every frame has the same size, so a size check would keep
      // a frame from an earlier run forever.
      if (src.isFile && (!dst.isFile || dst.lastModified() < src.lastModified())) {
        src.copyTo(dst, overwrite = true)
      }
    }
  }

  /** Reads one (C, H, W) float32 dump and scales it to an ARGB bitmap. */
  private fun frameBitmap(bin: File): Bitmap? {
    if (bin.length() != FRAME_FLOATS * 4L) {
      Log.w(TAG, "frame ${bin.name}: size ${bin.length()}")
      return null
    }
    val bytes = bin.readBytes()
    val px = IntArray(FRAME_H * FRAME_W)
    for (y in 0 until FRAME_H) {
      for (x in 0 until FRAME_W) {
        val idx = y * FRAME_W + x
        var rgb = 0xFF000000.toInt()
        for (c in 0..2) {
          val off = (c * FRAME_H * FRAME_W + idx) * 4
          val v =
            (bytes[off].toInt() and 0xFF) or
              ((bytes[off + 1].toInt() and 0xFF) shl 8) or
              ((bytes[off + 2].toInt() and 0xFF) shl 16) or
              ((bytes[off + 3].toInt() and 0xFF) shl 24)
          val f = Float.fromBits(v)
          val s = (f * 255.0f + 0.5f).toInt().coerceIn(0, 255)
          rgb = rgb or (s shl (16 - 8 * c))
        }
        px[idx] = rgb
      }
    }
    return Bitmap.createBitmap(px, FRAME_W, FRAME_H, Bitmap.Config.ARGB_8888)
  }
}
