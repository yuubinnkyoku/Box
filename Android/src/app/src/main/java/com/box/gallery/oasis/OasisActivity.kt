/*
 * Box W6: the Oasis screen.
 *
 * Runs the bundled Oasis CLI on the NPU, shows the frame that was decoded last and
 * the frames before it, and reports the position from the log the CLI writes. The
 * screen stays on, because the CPU clock falls to its idle floor when the display
 * sleeps, which changes the run.
 *
 *   adb shell am start -n com.box.gallery.qwen4/com.box.gallery.oasis.OasisActivity \
 *       --ei frames 8 --ei steps 100
 */

package com.box.gallery.oasis

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

class OasisActivity : Activity() {

  private lateinit var runner: OasisRunner
  private lateinit var startButton: Button
  private lateinit var stopButton: Button
  private lateinit var memView: TextView
  private lateinit var stateView: TextView
  private lateinit var progressView: TextView
  private lateinit var latestView: ImageView
  private lateinit var strip: LinearLayout

  private val handler = Handler(Looper.getMainLooper())
  private var shown = HashSet<String>()
  private var framesWanted = 8
  private var stepsWanted = 100

  private val tick = object : Runnable {
    override fun run() {
      refresh()
      handler.postDelayed(this, 1000)
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // The clock floor and Dozing are what make a run unusable, so the screen must stay on.
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    framesWanted = intent.getIntExtra("frames", 8)
    stepsWanted = intent.getIntExtra("steps", 100)
    runner = OasisRunner.instance(this)

    setContentView(buildUi())
    val mem = runner.memAvailableKb()
    memView.text =
      "MemAvailable %.1f GB (need %.0f GB)".format(mem / 1048576.0, OasisRunner.MEM_NEED_KB / 1048576.0)
    if (mem in 1 until OasisRunner.MEM_NEED_KB) {
      startButton.isEnabled = false
      stateView.text = "not enough memory to start"
    } else {
      stateView.text = "ready: %d frames, %d steps".format(framesWanted, stepsWanted)
    }
    handler.post(tick)
    // Show what an earlier run left on disk, so the screen is not empty after a restart.
    runner.frameDir.listFiles { f -> f.name.endsWith(".png") }?.sortedBy { it.name }?.forEach {
      showFrame(it)
    }
    // The gate script has no finger to press START with.
    if (intent.getBooleanExtra("autostart", false)) {
      startButton.post { start() }
    }
  }

  override fun onDestroy() {
    handler.removeCallbacks(tick)
    if (isFinishing) {
      runner.stop()
    }
    super.onDestroy()
  }

  private fun buildUi(): View {
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(Color.rgb(12, 12, 14))
      setPadding(24, 48, 24, 24)
    }

    val title = TextView(this).apply {
      text = "Oasis 500M on the NPU"
      setTextColor(Color.WHITE)
      textSize = 20f
    }
    memView = TextView(this).apply { setTextColor(Color.LTGRAY); textSize = 13f }
    stateView = TextView(this).apply { setTextColor(Color.LTGRAY); textSize = 13f }
    progressView = TextView(this).apply {
      setTextColor(Color.rgb(255, 196, 0))
      textSize = 15f
      text = "idle"
    }

    val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    startButton = Button(this).apply {
      text = "Start"
      setOnClickListener { start() }
    }
    stopButton = Button(this).apply {
      text = "Stop"
      isEnabled = false
      setOnClickListener {
        runner.stop()
        stateView.text = "stopped by the user"
        refresh()
      }
    }
    buttons.addView(startButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    buttons.addView(stopButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

    latestView = ImageView(this).apply {
      adjustViewBounds = true
      scaleType = ImageView.ScaleType.FIT_CENTER
    }
    strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

    root.addView(title)
    root.addView(memView)
    root.addView(stateView)
    root.addView(progressView)
    root.addView(buttons)
    root.addView(latestView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    root.addView(
      HorizontalScrollView(this).apply { addView(strip) },
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 200),
    )
    return root
  }

  private fun start() {
    OasisService.start(this, framesWanted, stepsWanted)
    shown.clear()
    strip.removeAllViews()
    latestView.setImageDrawable(null)
    startButton.isEnabled = false
    stopButton.isEnabled = true
    stateView.text = "running: loading the weights"
    progressView.text = "loading"
  }

  private fun refresh() {
    val mem = runner.memAvailableKb()
    val swap = runner.selfSwapKb()
    memView.text =
      "MemAvailable %.1f GB, own VmSwap %.0f MB".format(mem / 1048576.0, swap / 1024.0)

    if (swap > OasisRunner.SWAP_LIMIT_KB) {
      runner.stop()
      stateView.text = "stopped: own VmSwap above the 1.5 GiB guard"
      startButton.isEnabled = true
      stopButton.isEnabled = false
      return
    }

    runner.lastProgress()?.let { progressView.text = it }

    val newFrames = runner.convertNewFrames()
    for (png in newFrames) {
      showFrame(png)
    }
    runner.mirror()

    if (runner.isRunning) {
      stateView.text = "running"
      return
    }
    val exit = runner.exitCode()
    if (exit != null) {
      val done = runner.finished()
      stateView.text =
        when {
          done == null -> "the CLI exited with code $exit, see oasis_native.log"
          done.first -> "done: ${done.second}"
          else -> "the CLI failed: ${done.second}"
        }
      startButton.isEnabled = true
      stopButton.isEnabled = false
    }
  }

  private fun showFrame(png: File) {
    if (!shown.add(png.name)) {
      return
    }
    val bmp: Bitmap = BitmapFactory.decodeFile(png.absolutePath) ?: return
    latestView.setImageBitmap(bmp)
    val thumb = ImageView(this)
    thumb.setImageBitmap(bmp)
    thumb.scaleType = ImageView.ScaleType.FIT_CENTER
    thumb.setPadding(6, 6, 6, 6)
    thumb.layoutParams = LinearLayout.LayoutParams(320, 180)
    strip.addView(thumb)
    strip.gravity = Gravity.CENTER_VERTICAL
  }
}
