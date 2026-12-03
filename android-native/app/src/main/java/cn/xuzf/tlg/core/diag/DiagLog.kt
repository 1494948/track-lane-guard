package cn.xuzf.tlg.core.diag

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断日志。所有条目以 [TLG-DIAG] 开头，便于一条 grep 全部捞出来；
 * 同时落盘到 filesDir/diag.log，用户可在设置里导出（无需 root、无需 adb）。
 *
 * 规范：每条日志只记录"阶段 + 结果 + 关键数值"，不记录任何个人数据。
 */
object DiagLog {
    private const val TAG = "TLG-DIAG"
    private const val FILE = "diag.log"
    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())

    fun init(context: Context) {
        file = File(context.filesDir, FILE)
        // 保留最近一次会话：本次启动追加分隔线
        runCatching {
            file?.appendText("\n===== 启动 ${fmt.format(Date())} =====\n")
        }
        i("device", "${Build.MANUFACTURER}/${Build.MODEL} Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    }

    fun i(stage: String, msg: String) {
        val line = "${fmt.format(Date())} [$stage] $msg"
        Log.i(TAG, line)
        runCatching { file?.appendText("I $line\n") }
    }

    fun e(stage: String, msg: String, th: Throwable? = null) {
        val detail = th?.let { " ${it.javaClass.simpleName}: ${it.message}" } ?: ""
        val line = "${fmt.format(Date())} [$stage] $msg$detail"
        Log.e(TAG, line)
        runCatching { file?.appendText("E $line\n") }
        th?.let { t ->
            runCatching {
                val sw = java.io.StringWriter()
                t.printStackTrace(java.io.PrintWriter(sw))
                file?.appendText(sw.toString() + "\n")
            }
        }
    }

    /** 返回日志文件（可能为空），供 UI 分享 */
    fun file(context: Context): File? {
        if (file == null) file = File(context.filesDir, FILE)
        return file?.takeIf { it.exists() && it.length() > 0 }
    }
}
