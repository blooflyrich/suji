package com.suji.notes

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object NativeDiagLogger {
  private const val TAG = "FloralNativeDiag"
  private const val MAX_FILE_BYTES = 200 * 1024L
  private val lock = Any()
  private val handlerInstalled = AtomicBoolean(false)
  private val ioExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "suji-diag-log").apply { isDaemon = true }
  }

  private fun now(): String {
    return try {
      SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
    } catch (_: Throwable) {
      System.currentTimeMillis().toString()
    }
  }

  private fun appendFile(dir: File, name: String, content: String) {
    synchronized(lock) {
      try {
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, name)
        if (file.exists() && file.length() >= MAX_FILE_BYTES) {
          val prev = File(dir, "$name.prev")
          if (prev.exists()) prev.delete()
          file.renameTo(prev)
        }
        FileOutputStream(file, true).use { fos ->
          fos.write(content.toByteArray(Charsets.UTF_8))
          fos.flush()
        }
      } catch (err: Throwable) {
        Log.w(TAG, "appendFile($name) failed", err)
      }
    }
  }

  private fun logDir(context: Context): File {
    val dataPath = context.applicationContext.applicationInfo?.dataDir
    if (!dataPath.isNullOrBlank()) {
      val dir = File(dataPath)
      if (dir.exists() && dir.canWrite()) return dir
    }
    return context.applicationContext.filesDir
  }

  fun log(context: Context, tag: String, message: String) {
    val line = "[${now()}] [$tag] $message\n"
    Log.i(tag, message)
    val appCtx = context.applicationContext
    ioExecutor.execute { appendFile(logDir(appCtx), "native-diag.log", line) }
  }

  fun error(context: Context, tag: String, message: String, throwable: Throwable? = null) {
    val sb = StringBuilder()
    sb.append("[${now()}] [$tag] [ERROR] $message\n")
    if (throwable != null) {
      val sw = StringWriter()
      throwable.printStackTrace(PrintWriter(sw))
      sb.append(sw.toString())
      if (!sb.endsWith("\n")) sb.append("\n")
    }
    Log.e(tag, message, throwable)
    val appCtx = context.applicationContext
    val payload = sb.toString()
    ioExecutor.execute { appendFile(logDir(appCtx), "native-diag.log", payload) }
  }

  fun installUncaughtExceptionHandler(context: Context) {
    if (!handlerInstalled.compareAndSet(false, true)) return
    val appCtx = context.applicationContext
    val dir = logDir(appCtx)
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      try {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val record = buildString {
          append("[${now()}] [ANDROID-CRASH] thread=${thread.name}\n")
          append(sw.toString())
          append("\n")
        }
        appendFile(dir, "crash.log", record)
        appendFile(dir, "native-diag.log", record)
      } catch (_: Throwable) {
      } finally {
        previous?.uncaughtException(thread, throwable)
      }
    }
    log(appCtx, TAG, "UncaughtExceptionHandler installed (logDir=${dir.absolutePath})")
  }
}
