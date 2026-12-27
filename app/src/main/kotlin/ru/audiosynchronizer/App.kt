package ru.audiosynchronizer

import android.app.Application
import ru.audiosynchronizer.sync.SyncSession

class App : Application() {
    val session by lazy { SyncSession(this) }
}
