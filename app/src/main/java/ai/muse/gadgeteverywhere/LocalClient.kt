package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.chaquo.python.Python
import org.json.JSONObject
import java.util.concurrent.Executors

/** UI never blocks on Python or on native commands which need the main looper. */
object LocalClient {
    private val workers = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    fun execute(activity: Activity, command: String, params: JSONObject = JSONObject(), done: (JSONObject) -> Unit) {
        workers.execute {
            val result = invokePython(activity.applicationContext, command, params)
            activity.runOnUiThread { if (!activity.isDestroyed) done(result) }
        }
    }

    /** Context-backed variant for background/foreground services; delivers [done] on the main Looper. */
    fun execute(context: Context, command: String, params: JSONObject = JSONObject(), done: (JSONObject) -> Unit) {
        val app = context.applicationContext
        workers.execute {
            val result = invokePython(app, command, params)
            main.post { done(result) }
        }
    }

    private fun invokePython(appContext: Context, command: String, params: JSONObject): JSONObject = try {
        Startup.ensurePython(appContext)
        JSONObject(Python.getInstance().getModule("androidtv.service")
            .callAttr("invoke", command, params.toString()).toString())
    } catch (_: Exception) {
        JSONObject().put("ok", false).put("error", "Command failed; check service status")
    }
}
