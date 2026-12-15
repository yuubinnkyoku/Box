/*
 * Box W6: keeps the Oasis run in a foreground service.
 *
 * The rollout takes an hour. While the screen is in front the app process is in the top cgroup
 * and the forward takes 1.7 s, but as soon as another app comes to the front the system moves the
 * process to the background cgroup and the same forward takes 20 s. A foreground service keeps
 * the process out of that group, so the run survives a switch to another app.
 */

package com.box.gallery.oasis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat

class OasisService : Service() {

  companion object {
    private const val TAG = "BoxOasis"
    private const val CHANNEL = "oasis_run"
    private const val NOTIFICATION_ID = 41
    const val EXTRA_FRAMES = "frames"
    const val EXTRA_STEPS = "steps"

    fun start(ctx: Context, frames: Int, steps: Int) {
      val intent =
        Intent(ctx, OasisService::class.java)
          .putExtra(EXTRA_FRAMES, frames)
          .putExtra(EXTRA_STEPS, steps)
      ctx.startForegroundService(intent)
    }
  }

  private val handler = Handler(Looper.getMainLooper())
  private lateinit var runner: OasisRunner

  private val tick = object : Runnable {
    override fun run() {
      val progress = runner.lastProgress() ?: "loading the weights"
      notify(progress)
      if (runner.isRunning) {
        handler.postDelayed(this, 2000)
      } else {
        val done = runner.finished()
        notify(done?.second ?: "finished")
        stopSelf()
      }
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    runner = OasisRunner.instance(this)
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
      NotificationChannel(CHANNEL, "Oasis run", NotificationManager.IMPORTANCE_LOW)
    )
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val frames = intent?.getIntExtra(EXTRA_FRAMES, 8) ?: 8
    val steps = intent?.getIntExtra(EXTRA_STEPS, 100) ?: 100
    startForeground(NOTIFICATION_ID, build("starting"))
    if (!runner.isRunning) {
      val err = runner.start(frames, steps)
      Log.d(TAG, "service start frames=$frames steps=$steps err=$err")
      if (err != null) {
        notify(err)
        stopSelf()
        return START_NOT_STICKY
      }
    }
    handler.removeCallbacks(tick)
    handler.post(tick)
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    handler.removeCallbacks(tick)
    super.onDestroy()
  }

  private fun build(text: String): Notification {
    return NotificationCompat.Builder(this, CHANNEL)
      .setContentTitle("Oasis on the NPU")
      .setContentText(text)
      .setSmallIcon(android.R.drawable.stat_sys_upload)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .build()
  }

  private fun notify(text: String) {
    val manager = getSystemService(NotificationManager::class.java)
    manager.notify(NOTIFICATION_ID, build(text))
  }
}
