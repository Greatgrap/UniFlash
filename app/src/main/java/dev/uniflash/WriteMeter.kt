package dev.uniflash

import kotlin.math.ceil

internal data class WriteStats(
    val done: Long, val total: Long, val bytesPerSecond: Double, val remainingSeconds: Long?
)

// Count only completed, verified transfers. The estimate covers writing, not first boot.
internal class WriteMeter(private val total: Long, startMillis: Long) {
    private var previous = startMillis
    private var completed = 0L
    private var speed = 0.0

    fun sample(now: Long, done: Long): WriteStats? {
        val elapsed = now - previous
        if (elapsed < 1000 && done != total) return null
        if (elapsed >= 1000) {
            val rate = (done - completed) * 1000.0 / elapsed
            speed = if (speed == 0.0) rate else speed * 0.85 + rate * 0.15
            completed = done
            previous = now
        }
        val eta = if (speed > 0) ceil((total - done) / speed).toLong() else null
        return WriteStats(done, total, speed, eta)
    }
}
