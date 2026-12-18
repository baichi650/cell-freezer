package com.freezer.mobile

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineExceptionHandler

class FreezerApp : Application() {

    lateinit var container: AppContainer
        private set

    /**
     * Last-resort handler for exceptions escaping a `viewModelScope.launch`.
     *
     * View model coroutines have no supervisor and no exception handler, so an
     * uncaught throw inside one propagates to the thread's default handler and kills
     * the process. A malformed server payload or a transient I/O error should surface
     * as a message and a retry, not as a crash. This handler must never swallow
     * programming errors silently: it logs them.
     */
    val crashGuard = CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("FreezerApp", "Unhandled coroutine failure", throwable)
    }

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }

    companion object {
        fun container(context: Context): AppContainer =
            (context.applicationContext as FreezerApp).container
    }
}
