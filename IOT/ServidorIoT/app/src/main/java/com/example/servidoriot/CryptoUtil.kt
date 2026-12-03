package com.example.servidoriot

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cifrado de tramas IoT (ISO/IEC 27001 Anexo A - control criptográfico, ISO 27400).
 *
 * Formato de la trama en el cable (una línea de texto por mensaje):
 *     base64(IV) : base64(TEXTO_CIFRADO) : base64(HMAC)
 *
 *  - Confidencialidad: AES-128 en modo CBC con padding PKCS#5/7 y un IV aleatorio
 *    distinto para cada mensaje (dos tramas iguales nunca se ven iguales).
 *  - Integridad y autenticidad: HMAC-SHA256 calculado sobre IV + texto cifrado.
 *    Si alguien modifica un solo bit en el camino, la trama se rechaza.
 *
 * Las claves son pre-compartidas (PSK) entre servidor, cliente y Arduino.
 * IMPORTANTE: este archivo debe ser IDÉNTICO (salvo el package) en la app Cliente,
 * y las mismas claves deben ir en el sketch del Arduino.
 */
object CryptoUtil {

    // Clave AES-128: exactamente 16 bytes
    private val CLAVE_AES = "IoT-Inacap-AES16".toByteArray(Charsets.UTF_8)

    // Clave HMAC: distinta de la de cifrado (buena práctica: una clave por propósito)
    private val CLAVE_HMAC = "IoT-Inacap-HMAC-Integridad-2026!".toByteArray(Charsets.UTF_8)

    /** Solo para depurar el Arduino. En la entrega debe quedar en false. */
    const val PERMITIR_TEXTO_PLANO = false

    private val random = SecureRandom()

    fun cifrar(texto: String): String {
        val iv = ByteArray(16).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(CLAVE_AES, "AES"), IvParameterSpec(iv))
        val cifrado = cipher.doFinal(texto.toByteArray(Charsets.UTF_8))
        val mac = calcularHmac(iv + cifrado)
        return "${b64(iv)}:${b64(cifrado)}:${b64(mac)}"
    }

    /** Devuelve el texto original, o null si la trama no es válida o fue alterada. */
    fun descifrar(trama: String): String? {
        return try {
            val partes = trama.trim().split(":")
            if (partes.size != 3) return null

            val iv = desdeB64(partes[0])
            val cifrado = desdeB64(partes[1])
            val macRecibido = desdeB64(partes[2])
            if (iv.size != 16 || cifrado.isEmpty()) return null

            // Comparación en tiempo constante (evita ataques de temporización)
            val macEsperado = calcularHmac(iv + cifrado)
            if (!MessageDigest.isEqual(macEsperado, macRecibido)) return null

            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(CLAVE_AES, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(cifrado), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    private fun calcularHmac(datos: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(CLAVE_HMAC, "HmacSHA256"))
        return mac.doFinal(datos)
    }

    private fun b64(datos: ByteArray): String = Base64.encodeToString(datos, Base64.NO_WRAP)
    private fun desdeB64(texto: String): ByteArray = Base64.decode(texto, Base64.NO_WRAP)
}
