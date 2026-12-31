package io.github.wkbin.pocketlx.container

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

object ContainerRuntimeManager {
    @Volatile
    var activeDesktopContainerId: String? = null
        private set

    @Volatile
    private var stopDesktopCallback: (() -> Unit)? = null

    private val activeShellContainerIds = CopyOnWriteArraySet<String>()
    private val activeHeadlessCallbacks = ConcurrentHashMap<String, () -> Unit>()
    private val activeHeadlessNames = ConcurrentHashMap<String, String>()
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

    fun setHeadlessActive(
        containerId: String,
        active: Boolean,
        containerName: String = "",
        stopCallback: (() -> Unit)? = null
    ) {
        val changed = if (active) {
            val prev = activeHeadlessCallbacks.put(containerId, stopCallback ?: {})
            if (containerName.isNotBlank()) {
                activeHeadlessNames[containerId] = containerName
            }
            prev == null
        } else {
            activeHeadlessNames.remove(containerId)
            activeHeadlessCallbacks.remove(containerId) != null
        }
        if (changed) notifyChanged()
    }

    fun isDesktopRunning(containerId: String): Boolean = activeDesktopContainerId == containerId

    fun isHeadlessRunning(containerId: String): Boolean = activeHeadlessCallbacks.containsKey(containerId)

    fun activeHeadlessCount(): Int = activeHeadlessCallbacks.size

    fun firstActiveHeadless(): Pair<String, String>? {
        val entry = activeHeadlessCallbacks.entries.firstOrNull() ?: return null
        val name = activeHeadlessNames[entry.key]?.takeIf { it.isNotBlank() } ?: entry.key
        return entry.key to name
    }

    fun hasAnyActiveSession(): Boolean =
        activeDesktopContainerId != null || activeHeadlessCallbacks.isNotEmpty()

    fun isRunning(containerId: String): Boolean =
        activeDesktopContainerId == containerId ||
            activeShellContainerIds.contains(containerId) ||
            activeHeadlessCallbacks.containsKey(containerId)

    fun countRunning(containerIds: Collection<String>): Int =
        containerIds.count { isRunning(it) }

    fun requestStopDesktop() {
        stopDesktopCallback?.invoke()
    }

    fun requestStopHeadless(containerId: String) {
        activeHeadlessCallbacks[containerId]?.invoke()
    }

    fun requestStopAll() {
        stopDesktopCallback?.invoke()
        val callbacks = activeHeadlessCallbacks.values.toList()
        for (cb in callbacks) {
            try {
                cb.invoke()
            } catch (_: Throwable) {
            }
        }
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
