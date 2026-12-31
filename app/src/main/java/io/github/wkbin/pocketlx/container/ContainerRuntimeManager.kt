package io.github.wkbin.pocketlx.container

import java.util.concurrent.CopyOnWriteArraySet

object ContainerRuntimeManager {
    @Volatile
    var activeDesktopContainerId: String? = null
        private set

    @Volatile
    private var stopDesktopCallback: (() -> Unit)? = null

    private val activeShellContainerIds = CopyOnWriteArraySet<String>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun setActiveDesktop(containerId: String?, stopCallback: (() -> Unit)? = null) {
        activeDesktopContainerId = containerId
        stopDesktopCallback = stopCallback
        notifyChanged()
    }

    fun clearActiveDesktop(containerId: String) {
        if (activeDesktopContainerId == containerId) {
            activeDesktopContainerId = null
            stopDesktopCallback = null
            notifyChanged()
        }
    }

    fun setShellActive(containerId: String, active: Boolean) {
        val changed = if (active) {
            activeShellContainerIds.add(containerId)
        } else {
            activeShellContainerIds.remove(containerId)
        }
        if (changed) notifyChanged()
    }

    fun isDesktopRunning(containerId: String): Boolean = activeDesktopContainerId == containerId

    fun isRunning(containerId: String): Boolean =
        activeDesktopContainerId == containerId || activeShellContainerIds.contains(containerId)

    fun countRunning(containerIds: Collection<String>): Int =
        containerIds.count { isRunning(it) }

    fun requestStopDesktop() {
        stopDesktopCallback?.invoke()
    }

    private fun notifyChanged() {
        for (l in listeners) {
            try {
                l()
            } catch (_: Throwable) {
            }
        }
    }
}
