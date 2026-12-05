/*
 * Box Qwen4: headless harness for the Phase 79 device measurements.
 *
 * Started over adb with an explicit model path. It loads the model through the
 * same JNI bridge as the chat screen, runs one measurement, and writes the
 * result to a file in the app external files directory.
 *
 *   adb shell am start -n com.box.gallery.qwen4/com.google.ai.edge.gallery.selftest.SelfTestActivity \
 *       --es model /path/model.gguf --es mode bench --ei nr 4
 */

package com.google.ai.edge.gallery.selftest

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.jegly.offlineLLM.smollm.SmolLM
import java.io.File
import kotlinx.coroutines.runBlocking

class SelfTestActivity : Activity() {
  companion object {
    private const val TAG = "BoxQwen4SelfTest"
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val modelPath = intent.getStringExtra("model")
    val mode = intent.getStringExtra("mode") ?: "bench"
    val nr = intent.getIntExtra("nr", 4)
    val ctx = intent.getIntExtra("ctx", 512)
    val dumpPath = intent.getStringExtra("dump") ?: ""
    val tokenCsv = intent.getStringExtra("tokens") ?: ""
    val prompt = intent.getStringExtra("prompt") ?: "The capital of Japan is"
    val resultFile = File(getExternalFilesDir(null), intent.getStringExtra("out") ?: "selftest.txt")

    if (modelPath.isNullOrEmpty()) {
      finishWith(resultFile, "ERROR missing model extra\n")
      return
    }

    Thread {
      val sb = StringBuilder()
      val started = System.currentTimeMillis()
      sb.append("mode=$mode model=$modelPath ctx=$ctx nr=$nr\n")
      var smol: SmolLM? = null
      try {
        smol = SmolLM()
        smol.setLogFile(File(getExternalFilesDir(null), "llama_native.log").absolutePath)
        val t0 = System.currentTimeMillis()
        runBlocking {
          smol.load(
            modelPath = modelPath,
            params = SmolLM.InferenceParams(
              contextSize = ctx.toLong(),
              // Match the chat path in LlamaCppModelHelper.
              numThreads = Runtime.getRuntime().availableProcessors().coerceAtMost(8),
              useMmap = true,
              useMlock = false,
            ),
          )
        }
        sb.append("load_ms=${System.currentTimeMillis() - t0}\n")

        when (mode) {
          "bench" -> sb.append(smol.benchModel(512, 32, 1, nr)).append("\n")
          "tokens" -> {
            val ids = tokenCsv.split(",").filter { it.isNotBlank() }.map { it.trim().toInt() }
            val t1 = System.currentTimeMillis()
            val argmax = smol.evalTokens(ids.toIntArray(), dumpPath)
            sb.append("eval_ms=${System.currentTimeMillis() - t1}\n")
            sb.append("argmax=${argmax.joinToString(",")}\n")
          }
          "gen" -> {
            val t1 = System.currentTimeMillis()
            val text = smol.getResponse(prompt)
            val elapsed = System.currentTimeMillis() - t1
            val tps = smol.getResponseGenerationSpeed()
            sb.append("gen_ms=$elapsed tok_per_s=$tps ms_per_step=${(1000.0 / tps).toInt()}\n")
            sb.append("thinking_open=").append(smol.isThinkingOpen()).append("\n")
            sb.append("text=").append(text.replace("\n", "\\n")).append("\n")
          }
          else -> sb.append("ERROR unknown mode $mode\n")
        }
      } catch (t: Throwable) {
        sb.append("ERROR ").append(t.javaClass.simpleName).append(": ").append(t.message).append("\n")
        Log.e(TAG, "self test failed", t)
      } finally {
        try {
          smol?.close()
        } catch (t: Throwable) {
          Log.e(TAG, "close failed", t)
        }
      }
      sb.append("total_ms=").append(System.currentTimeMillis() - started).append("\n")
      finishWith(resultFile, sb.toString())
    }.start()
  }

  private fun finishWith(resultFile: File, text: String) {
    Log.i(TAG, text)
    try {
      resultFile.parentFile?.mkdirs()
      resultFile.writeText(text)
    } catch (t: Throwable) {
      Log.e(TAG, "cannot write $resultFile", t)
    }
    runOnUiThread { finish() }
  }
}
