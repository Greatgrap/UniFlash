package dev.uniflash

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.Build

internal fun <T> UsbDeviceConnection.withFlashDisk(device: UsbDevice, operation: (LoaderDisk) -> T): T {
    check(device.matchesM10Profile() && M10Mode.detect(rawDescriptors) == M10Mode.LOADER)
    val intf = device.getInterface(0)
    val endpoints = List(2) { intf.getEndpoint(it) }
    val input = endpoints.single { it.address == 0x81 }
    val output = endpoints.single { it.address == 0x02 }
    check(claimInterface(intf, false)) { "无法独占 Loader 接口" }
    try {
        val bus = object : Bulk {
            // Android before API 28 limits each bulkTransfer to 16 KiB.
            private val limit = if (Build.VERSION.SDK_INT < 28) 16384 else 131072
            override fun send(bytes: ByteArray, length: Int) {
                for (off in 0 until length step limit) {
                    val n = minOf(limit, length - off)
                    val sent = bulkTransfer(output, bytes, off, n, 15000)
                    check(sent == n) { "USB OUT $sent/$n" }
                }
            }
            override fun receive(bytes: ByteArray, length: Int): Int {
                for (off in 0 until length step limit) {
                    val n = minOf(limit, length - off)
                    val got = bulkTransfer(input, bytes, off, n, 15000)
                    check(got > 0) { "USB IN $got/$n" }
                    if (got != n) return off + got
                }
                return length
            }
        }
        return operation(LoaderDisk(bus))
    } finally {
        releaseInterface(intf)
    }
}

// Match the observed M10 interface, not every Rockchip product or USB mass storage device.
fun UsbDevice.matchesM10Profile(): Boolean {
    if (vendorId != 0x2207 || productId != 0x330e || interfaceCount != 1) return false
    val intf = getInterface(0)
    if (intf.id != 0 || intf.alternateSetting != 0 || intf.interfaceClass != 255 ||
        intf.interfaceSubclass != 6 || intf.interfaceProtocol != 5 || intf.endpointCount != 2
    ) return false
    val endpoints = List(2) { intf.getEndpoint(it) }
    return endpoints.all { it.type == 2 } && endpoints.map { it.address }.toSet() == setOf(0x81, 0x02)
}

// Mirrors the two RAM stages of rkdeveloptool db, not wl.
fun UsbDeviceConnection.loadRam(device: UsbDevice, loader: M10Loader): String {
    require(device.matchesM10Profile())
    check(M10Mode.detect(rawDescriptors) == M10Mode.MASKROM) {
        "未匹配 M10 MaskROM 描述符"
    }
    val intf = device.getInterface(0)
    check(claimInterface(intf, false)) { "无法独占接口 0" }
    try {
        fun send(index: Int, data: ByteArray) {
            for (offset in data.indices step 4096) {
                val size = minOf(data.size - offset, 4096)
                val count = controlTransfer(0x40, 0x0c, 0, index, data, offset, size, 5000)
                check(count == size) { "RAM 0x${index.toString(16)} offset=$offset OUT $count/$size" }
            }
        }
        send(0x471, loader.ddr)
        Thread.sleep(1)
        send(0x472, loader.usbPlug)
        return "RAM 传输完成 · DDR + usbplug。等待约 3 秒，重新授权并读取描述符确认模式。"
    } finally {
        releaseInterface(intf)
    }
}

