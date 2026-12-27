package com.example.nfcdrop

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

val OK = byteArrayOf(0x90.toByte(), 0x00)

class CardService : HostApduService() {
    companion object { @Volatile var token: String? = null }

    override fun processCommandApdu(apdu: ByteArray, extras: Bundle?): ByteArray {
        val t = token ?: return byteArrayOf(0x6A, 0x82.toByte()) // مش في وضع الاستقبال
        return t.toByteArray() + OK
    }

    override fun onDeactivated(reason: Int) {}
}
