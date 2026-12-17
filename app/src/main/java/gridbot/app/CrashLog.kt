package gridbot.app

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 앱이 죽거나 오류가 나면 내용을 파일에 남겨 두고, 그리드봇 앱 화면에서 보여줘요. */
object CrashLog {
    private const val FILE = "crash.txt"

    fun install(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            write(app, "앱 강제 종료 (${thread.name})", e)
            prev?.uncaughtException(thread, e)
        }
    }

    fun write(ctx: Context, title: String, t: Throwable) {
        runCatching {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA).format(Date())
            val text = "[$time] $title\n${sw.toString().lines().take(25).joinToString("\n")}\n"
            File(ctx.filesDir, FILE).writeText(text)
        }
    }

    fun read(ctx: Context): String? =
        runCatching { File(ctx.filesDir, FILE).takeIf { it.exists() }?.readText() }.getOrNull()

    fun clear(ctx: Context) {
        runCatching { File(ctx.filesDir, FILE).delete() }
    }
}
