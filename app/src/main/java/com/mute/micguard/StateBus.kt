package com.mute.micguard

import java.util.concurrent.CopyOnWriteArraySet

/** 极简状态总线，仅用于 Activity 与前台服务之间同步 UI。 */
object StateBus {
    private val listeners = CopyOnWriteArraySet<(Boolean) -> Unit>()
    @Volatile private var running = false

    val isRunning: Boolean get() = running

    fun setRunning(value: Boolean) {
        if (running == value) return
        running = value
        listeners.forEach { it(value) }
    }

    fun register(l: (Boolean) -> Unit) {
        listeners.add(l)
        l(running)
    }

    fun unregister(l: (Boolean) -> Unit) {
        listeners.remove(l)
    }
}
