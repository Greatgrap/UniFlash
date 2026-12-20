package dev.uniflash

// Android may expose the interface descriptors only after the permission dialog.
// VID/PID are sufficient to ask, never to claim an interface or write to storage.
internal fun isM10UsbId(vendor: Int, product: Int) = vendor == 0x2207 && product == 0x330e

/** One automatic prompt and one read-only inspection per physical attachment. */
internal class UsbConnection {
    private val prompted = mutableSetOf<Int>()
    private val inspected = mutableSetOf<Int>()

    fun sync(attached: Set<Int>) {
        prompted.retainAll(attached)
        inspected.retainAll(attached)
    }

    fun start(id: Int, granted: Boolean, manual: Boolean): Boolean {
        val attempts = if (granted) inspected else prompted
        return attempts.add(id) || manual
    }
}
