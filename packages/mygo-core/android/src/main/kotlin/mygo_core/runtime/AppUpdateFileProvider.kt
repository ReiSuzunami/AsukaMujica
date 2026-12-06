package mygo_core.runtime

import androidx.core.content.FileProvider

/** Dedicated FileProvider isolating read-only APK update URIs from Asuka's built-in FileProvider. */
class AppUpdateFileProvider : FileProvider()
