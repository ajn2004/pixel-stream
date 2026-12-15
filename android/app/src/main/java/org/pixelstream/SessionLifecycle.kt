package org.pixelstream

/** Grace period protects initial Roku setup; thereafter inactivity ends capture. */
object SessionLifecycle {
    fun shouldStop(sessionAgeMs: Long, requestIdleMs: Long, graceMs: Long, idleMs: Long): Boolean =
        sessionAgeMs >= graceMs && requestIdleMs >= idleMs
}
