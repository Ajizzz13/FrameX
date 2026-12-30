package io.framex.app.bridge

/** Events the native session pushes back to Kotlin through a JNI global reference. */
interface RecorderCallback {
    fun onStatsUpdate(statsJson: String)

    fun onError(code: Int, message: String)

    fun onReplaySaved(path: String)
}
