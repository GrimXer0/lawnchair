package app.lawnchair.modepresets

import android.os.Handler
import android.os.Looper
import com.hamondev.shevery.api.SheveryPrivilege
import com.hamondev.shevery.api.SheveryProvider
import kotlin.concurrent.thread

/**
 * Defers [SheveryPrivilege.connectFast] off [onCreate] so resolving the provider cannot
 * recursively re-enter [SheveryProvider.onCreate].
 */
class SafeSheveryProvider : SheveryProvider() {
    override fun onCreate(): Boolean {
        val appContext = context?.applicationContext ?: return true
        Handler(Looper.getMainLooper()).post {
            thread(name = "shevery-connect", isDaemon = true) {
                runCatching { SheveryPrivilege.connectFast(appContext) }
            }
        }
        return true
    }
}
