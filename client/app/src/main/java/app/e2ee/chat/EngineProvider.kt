package app.e2ee.chat

import android.app.Application
import android.content.Context

/**
 * One Engine per process.
 *
 * The Activity and the foreground service must share it: two instances would
 * both open the sealed vault and corrupt the ratchet state.
 */
object EngineProvider {
    @Volatile
    private var instance: Engine? = null

    fun get(context: Context): Engine = instance ?: synchronized(this) {
        instance ?: Engine(context.applicationContext as Application).also { instance = it }
    }
}
