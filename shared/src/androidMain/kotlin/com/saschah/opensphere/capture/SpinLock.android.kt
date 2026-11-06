package com.saschah.opensphere.capture

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock as jWithLock

actual class SpinLock actual constructor() {
    private val lock = ReentrantLock()
    actual fun <T> withLock(block: () -> T): T = lock.jWithLock(block)
}
