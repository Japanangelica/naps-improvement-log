package app.screentranslator

import android.app.Application

/** State shared by the settings screen and the floating button. */
class App : Application() {
    val usage by lazy { Usage(this, Prefs(this)) }
    val cache by lazy { Cache(this) }
    var brain: Brain? = null
}
