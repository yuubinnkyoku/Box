/*
 * Copyright 2025 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.box.gallery

import android.app.Application
import android.system.Os
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.security.OfflineMode
import com.google.ai.edge.gallery.security.SecurityAuditLog
import com.google.ai.edge.gallery.ui.theme.ThemeSettings
import com.google.firebase.FirebaseApp
import dagger.hilt.android.HiltAndroidApp
import java.io.File
import java.util.zip.ZipFile
import javax.inject.Inject

@HiltAndroidApp
class GalleryApplication : Application() {

  @Inject lateinit var dataStoreRepository: DataStoreRepository

  override fun onCreate() {
    super.onCreate()

    // Box Qwen4: FastRPC resolves the HTP skel by path. The native libs live
    // inside the APK (base.apk!/lib/arm64-v8a), which FastRPC cannot open, so
    // extract the skel to a real directory first.
    Os.setenv("ADSP_LIBRARY_PATH", installHtpSkel(), true)

    // Load saved theme.
    ThemeSettings.themeOverride.value = dataStoreRepository.readTheme()

    FirebaseApp.initializeApp(this)

    // Box: Initialize offline mode from saved preference
    OfflineMode.init(this)

    SecurityAuditLog.log(this, "APPLICATION_CREATED")
  }

  /** Extracts the HTP skel from the APK and returns the directory holding it. */
  private fun installHtpSkel(): String {
    val dir = File(filesDir, "htp")
    val dest = File(dir, "libggml-htp-v81.so")
    if (!dest.exists() || dest.length() == 0L) {
      dir.mkdirs()
      try {
        ZipFile(applicationInfo.sourceDir).use { zip ->
          val entry = zip.getEntry("lib/arm64-v8a/libggml-htp-v81.so")
          if (entry != null) {
            zip.getInputStream(entry).use { input -> dest.outputStream().use { input.copyTo(it) } }
          }
        }
      } catch (_: Exception) {
      }
    }
    return dir.absolutePath
  }
}
