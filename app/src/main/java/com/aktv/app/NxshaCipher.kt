package com.aktv.app

import com.dylibso.chicory.runtime.HostFunction
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.Store
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.types.FunctionType
import com.dylibso.chicory.wasm.types.ValType
import java.security.SecureRandom

/**
 * Native WebAssembly runner for `nxsha_v8.wasm` using Chicory, providing `v8.` XChaCha20-Poly1305
 * encryption (`f6`) and decryption (`d1`) for `nxsha.space` API payloads without a WebView.
 */
internal object NxshaCipher {
    private val rng = SecureRandom()
    private val lock = Any()

    private var instance: Instance? = null

    private fun ensureInstance(): Instance {
        instance?.let { return it }
        val stream = NxshaCipher::class.java.classLoader?.getResourceAsStream("nxsha_v8.wasm")
            ?: throw IllegalStateException("nxsha_v8.wasm missing from classpath resources")
        val module = stream.use { Parser.parse(it) }
        val z4 = HostFunction(
            "env",
            "z4",
            FunctionType.of(listOf(ValType.I32, ValType.I32), emptyList())
        ) { inst, args ->
            val ptr = args[0].toInt()
            val len = args[1].toInt()
            if (len > 0) {
                val bytes = ByteArray(len)
                rng.nextBytes(bytes)
                inst.memory().write(ptr, bytes)
            }
            null
        }
        val store = Store().addFunction(z4)
        val created = store.instantiate("nxsha_v8", module)
        instance = created
        return created
    }

    fun encrypt(json: String): String? = runCatching {
        synchronized(lock) {
            callWasm("f6", json)
        }
    }.getOrNull()

    fun decrypt(hash: String): String? = runCatching {
        synchronized(lock) {
            callWasm("d1", hash)
        }
    }.getOrNull()

    private fun callWasm(fnName: String, input: String): String? {
        val inst = ensureInstance()
        val mem = inst.memory()
        val k0 = inst.export("k0")
        val fn = inst.export(fnName)
        val u8 = inst.export("u8")
        val w3 = inst.export("w3")

        val bytes = input.toByteArray(Charsets.UTF_8)
        val inPtr = k0.apply(bytes.size.toLong())[0].toInt()
        if (bytes.isNotEmpty()) {
            mem.write(inPtr, bytes)
        }
        val outPtr = fn.apply(inPtr.toLong(), bytes.size.toLong())[0].toInt()
        val outLen = u8.apply()[0].toInt()
        val result = if (outPtr != 0 && outLen > 0) {
            String(mem.readBytes(outPtr, outLen), Charsets.UTF_8)
        } else {
            null
        }
        w3.apply(inPtr.toLong(), bytes.size.toLong())
        if (outPtr != 0) {
            w3.apply(outPtr.toLong(), outLen.toLong())
        }
        return result
    }
}
