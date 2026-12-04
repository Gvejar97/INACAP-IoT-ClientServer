package com.example.clienteiot

import android.content.Context
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.activity.result.contract.ActivityResultContracts
import android.provider.Settings
import android.os.Build
import android.net.Uri
import android.content.pm.PackageManager
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Nodo emisor / control remoto.
 *  - Avisa al instante si no hay WiFi (no deja creer que "se envió" cuando no).
 *  - Cada envío tiene tiempo límite y se puede cancelar.
 *  - Solo muestra "enviado" cuando el servidor responde "OK" (confirmación real).
 *  - Sin conexión, las tramas quedan en una cola local y se sincronizan al volver la red.
 *  - Puede enviar órdenes al actuador (ventilador) a través del servidor.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val PUERTO = 8888
        private const val TIMEOUT_MS = 5_000
        private val REGEX_IPV4 =
            Regex("^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$")
    }

    private lateinit var tvEstadoRed: TextView
    private lateinit var etIpServidor: EditText
    private lateinit var etTemperatura: EditText
    private lateinit var rgPuerta: RadioGroup
    private lateinit var btnEnviar: Button
    private lateinit var btnCancelar: Button
    private lateinit var pbEnviando: ProgressBar
    private lateinit var tvEstadoEnvio: TextView
    private lateinit var tvPendientes: TextView
    private lateinit var btnReintentar: Button
    private lateinit var btnLimpiar: Button
    private lateinit var btnVentOn: Button
    private lateinit var btnVentOff: Button
    private lateinit var tvEstadoComando: TextView
    private lateinit var tvEstadoInvernadero: TextView
    private lateinit var btnConsultar: Button

    // Monitoreo en vivo: consulta el estado al servidor cada 5 s mientras la app está visible
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var consultando = false
    private val consultaPeriodica = object : Runnable {
        override fun run() {
            consultarEstado(manual = false)
            handler.postDelayed(this, 5_000)
        }
    }

    // Todas las operaciones de red pasan por un solo hilo: nunca se pisan entre sí
    private val red = Executors.newSingleThreadExecutor()
    @Volatile private var socketActual: Socket? = null
    @Volatile private var cancelado = false
    private var enviando = false

    private val redesWifi = mutableSetOf<Network>()
    private var hayRed = false
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val cola by lazy { ColaPendientes(this) }
    private val prefs by lazy { getSharedPreferences("cliente_iot", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvEstadoRed = findViewById(R.id.tvEstadoRed)
        etIpServidor = findViewById(R.id.etIpServidor)
        etTemperatura = findViewById(R.id.etTemperatura)
        rgPuerta = findViewById(R.id.rgPuerta)
        btnEnviar = findViewById(R.id.btnEnviar)
        btnCancelar = findViewById(R.id.btnCancelar)
        pbEnviando = findViewById(R.id.pbEnviando)
        tvEstadoEnvio = findViewById(R.id.tvEstadoEnvio)
        tvPendientes = findViewById(R.id.tvPendientes)
        btnReintentar = findViewById(R.id.btnReintentar)
        btnLimpiar = findViewById(R.id.btnLimpiar)
        btnVentOn = findViewById(R.id.btnVentOn)
        btnVentOff = findViewById(R.id.btnVentOff)
        tvEstadoComando = findViewById(R.id.tvEstadoComando)
        tvEstadoInvernadero = findViewById(R.id.tvEstadoInvernadero)
        btnConsultar = findViewById(R.id.btnConsultar)
        btnConsultar.setOnClickListener { consultarEstado(manual = true) }

        // Se recuerda la IP del servidor para no escribirla cada vez
        etIpServidor.setText(prefs.getString("ip_servidor", ""))

        btnEnviar.setOnClickListener { enviarDatos() }
        btnCancelar.setOnClickListener { cancelarEnvio() }
        btnReintentar.setOnClickListener { sincronizarPendientes(manual = true) }
        btnLimpiar.setOnClickListener { limpiarFormulario() }
        btnVentOn.setOnClickListener { enviarComando("VENT:ON") }
        btnVentOff.setOnClickListener { enviarComando("VENT:OFF") }

        tvEstadoRed.setOnClickListener { if (!tienePermisoRedLocal()) solicitarPermisoRedLocal() }

        actualizarUiRed()
        actualizarPendientes()
        registrarMonitorDeRed()
        solicitarPermisoRedLocal()
    }

    // Solo se consulta con la app en pantalla: en segundo plano no gasta batería ni datos
    override fun onResume() {
        super.onResume()
        handler.post(consultaPeriodica)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(consultaPeriodica)
    }

    override fun onDestroy() {
        super.onDestroy()
        networkCallback?.let { cb ->
            try { connectivityManager?.unregisterNetworkCallback(cb) } catch (e: Exception) { }
        }
        try { socketActual?.close() } catch (e: Exception) { }
        red.shutdownNow()
    }

    // ===================================================================== monitoreo de red

    private fun registrarMonitorDeRed() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm

        // Se vigila específicamente el WiFi (la red local donde está el servidor),
        // aunque no tenga salida a Internet (por ejemplo, el hotspot de un teléfono).
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread {
                    redesWifi.add(network)
                    cambiarEstadoRed()
                }
            }

            override fun onLost(network: Network) {
                runOnUiThread {
                    redesWifi.remove(network)
                    cambiarEstadoRed()
                }
            }
        }
        try {
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        } catch (e: Exception) {
            // Si no se puede monitorear, se asume que hay red y se informa por errores de envío
            hayRed = true
            actualizarUiRed()
        }
    }

    private fun cambiarEstadoRed() {
        val antes = hayRed
        hayRed = redesWifi.isNotEmpty()
        actualizarUiRed()
        if (!antes && hayRed) {
            // Volvió la conexión: se envía automáticamente lo que quedó pendiente
            sincronizarPendientes(manual = false)
        } else if (antes && !hayRed) {
            tvEstadoEnvio.text = "Se perdió la conexión WiFi. Los datos nuevos se guardarán en el dispositivo."
        }
    }

    private fun actualizarUiRed() {
        if (!tienePermisoRedLocal()) {
            tvEstadoRed.text = "⚠ FALTA EL PERMISO DE RED LOCAL: Android bloquea los envíos. Toque aquí para concederlo."
            tvEstadoRed.setBackgroundColor(Color.parseColor("#E65100"))
            btnEnviar.text = "Guardar (falta permiso de red)"
            actualizarBotones()
            return
        }
        if (hayRed) {
            tvEstadoRed.text = "● Conectado a WiFi"
            tvEstadoRed.setBackgroundColor(Color.parseColor("#2E7D32"))
            btnEnviar.text = "Enviar trama al servidor"
        } else {
            tvEstadoRed.text = "⚠ SIN CONEXIÓN WIFI: los datos se guardarán y se enviarán al reconectar"
            tvEstadoRed.setBackgroundColor(Color.parseColor("#C62828"))
            btnEnviar.text = "Guardar (se enviará al reconectar)"
        }
        actualizarBotones()
    }

    private fun actualizarBotones() {
        btnEnviar.isEnabled = !enviando
        btnLimpiar.isEnabled = !enviando
        btnCancelar.visibility = if (enviando) View.VISIBLE else View.GONE
        pbEnviando.visibility = if (enviando) View.VISIBLE else View.GONE
        // Las órdenes al actuador requieren conexión: no se guardan para después
        val puedeUsarRed = hayRed && tienePermisoRedLocal() && !enviando
        btnVentOn.isEnabled = puedeUsarRed
        btnVentOff.isEnabled = puedeUsarRed
        btnReintentar.isEnabled = puedeUsarRed
    }

    private fun setEnviando(valor: Boolean) {
        enviando = valor
        actualizarBotones()
    }


    // ===================================================================== permiso de red local

    /**
     * Android 17 bloquea por defecto el tráfico a la red local (WiFi/hotspot) para apps con
     * targetSdk 37, a menos que el usuario conceda ACCESS_LOCAL_NETWORK en tiempo de ejecución.
     */
    private val permisoRedLocal = "android.permission.ACCESS_LOCAL_NETWORK"

    private val lanzadorPermisoRedLocal =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { actualizarUiRed() }

    private fun tienePermisoRedLocal(): Boolean =
        Build.VERSION.SDK_INT < 37 ||
            ContextCompat.checkSelfPermission(this, permisoRedLocal) == PackageManager.PERMISSION_GRANTED

    private fun solicitarPermisoRedLocal() {
        if (tienePermisoRedLocal()) return
        val prefsPermiso = getSharedPreferences("permisos", MODE_PRIVATE)
        val yaPedido = prefsPermiso.getBoolean("red_local_pedido", false)
        if (yaPedido && !shouldShowRequestPermissionRationale(permisoRedLocal)) {
            // El usuario lo rechazó de forma permanente: se abre la configuración de la app
            Toast.makeText(this, "Active el permiso \"Dispositivos cercanos / red local\"", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
        } else {
            prefsPermiso.edit().putBoolean("red_local_pedido", true).apply()
            lanzadorPermisoRedLocal.launch(permisoRedLocal)
        }
    }

    // ===================================================================== envío de datos

    private fun leerIp(): String? {
        val ip = etIpServidor.text.toString().trim()
        if (!REGEX_IPV4.matches(ip)) {
            etIpServidor.error = "IP inválida (ej: 192.168.1.20)"
            return null
        }
        prefs.edit().putString("ip_servidor", ip).apply()
        return ip
    }

    private fun enviarDatos() {
        val ip = leerIp() ?: return

        val temp = etTemperatura.text.toString().trim().replace(',', '.').toDoubleOrNull()
        if (temp == null || temp < -40.0 || temp > 85.0) {
            etTemperatura.error = "Temperatura entre -40 y 85 °C"
            return
        }
        val puerta = when (rgPuerta.checkedRadioButtonId) {
            R.id.rbAbierta -> "Abierta"
            R.id.rbCerrada -> "Cerrada"
            else -> {
                tvEstadoEnvio.text = "Seleccione el estado de la puerta"
                return
            }
        }

        // TS = momento de la captura; si se envía tarde, el servidor guarda la hora real
        val trama = String.format(
            Locale.US, "TEMP:%.1f|PUERTA:%s|TS:%d", temp, puerta, System.currentTimeMillis()
        )

        if (!hayRed || !tienePermisoRedLocal()) {
            val motivo = if (!hayRed) "Sin conexión WiFi" else "Falta el permiso de red local"
            guardarEnCola(trama, "$motivo: la trama se guardó en el dispositivo")
            if (!tienePermisoRedLocal()) solicitarPermisoRedLocal()
            return
        }

        cancelado = false
        setEnviando(true)
        tvEstadoEnvio.text = "Enviando a $ip..."

        red.execute {
            val (mensaje, guardar) = try {
                when (val resp = enviarAlServidor(ip, trama)) {
                    "OK" -> "✓ Trama recibida y guardada por el servidor" to false
                    "ERROR:FORMATO" -> "✗ El servidor rechazó los datos (formato inválido)" to false
                    "ERROR:CIFRADO" -> "✗ El servidor rechazó la trama (clave de cifrado distinta)" to false
                    else -> "✗ Respuesta inesperada del servidor: $resp" to false
                }
            } catch (e: Exception) {
                if (cancelado) "Envío cancelado por el usuario (no se guardó)" to false
                else "✗ ${describirError(e)}" to true
            }
            runOnUiThread {
                setEnviando(false)
                if (guardar) guardarEnCola(trama, mensaje) else tvEstadoEnvio.text = mensaje
            }
        }
    }

    private fun guardarEnCola(trama: String, motivo: String) {
        red.execute {
            cola.agregar(trama)
            val n = cola.cantidad()
            runOnUiThread {
                tvEstadoEnvio.text = "$motivo\nGuardada en cola ($n pendientes). Se reenviará automáticamente."
                actualizarPendientes()
            }
        }
    }

    private fun cancelarEnvio() {
        cancelado = true
        tvEstadoEnvio.text = "Cancelando..."
        // Cerrar el socket interrumpe de inmediato el connect/lectura en curso
        Thread { try { socketActual?.close() } catch (e: Exception) { } }.start()
    }

    private fun limpiarFormulario() {
        etTemperatura.text.clear()
        etTemperatura.error = null
        rgPuerta.clearCheck()
        tvEstadoEnvio.text = "Esperando envío..."
    }

    /**
     * Abre la conexión, envía la línea cifrada y espera la respuesta del servidor.
     * Debe llamarse desde el hilo de red. Lanza excepción si falla o se cancela.
     */
    private fun enviarAlServidor(ip: String, plano: String): String {
        val socket = Socket()
        socketActual = socket
        try {
            try {
                socket.connect(InetSocketAddress(ip, PUERTO), TIMEOUT_MS)
            } catch (e: SocketTimeoutException) {
                throw ErrorConexion(
                    "No se pudo llegar a $ip en ${TIMEOUT_MS / 1000} s. Revise que la IP sea la que " +
                            "muestra el servidor, que ambos estén en la misma red y el permiso de red local."
                )
            }
            socket.soTimeout = TIMEOUT_MS
            val writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8), true)
            writer.println(CryptoUtil.cifrar(plano))

            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val respuesta = reader.readLine() ?: throw IOException("El servidor cerró la conexión sin responder")
            return CryptoUtil.descifrar(respuesta)
                ?: throw IOException("Respuesta del servidor no válida (falló verificación de cifrado)")
        } finally {
            try { socket.close() } catch (e: Exception) { }
            socketActual = null
        }
    }

    /** Error de conexión con un mensaje ya listo para mostrar. */
    private class ErrorConexion(mensaje: String) : IOException(mensaje)

    private fun describirError(e: Exception): String = when {
        e is ErrorConexion -> e.message ?: "Error de conexión"
        e is SocketTimeoutException ->
            "Se conectó al servidor, pero no respondió en ${TIMEOUT_MS / 1000} s"
        e is SecurityException || (e.message ?: "").contains("EACCES") || (e.message ?: "").contains("ermission") ->
            "Android bloqueó la conexión: falta el permiso de red local"
        e is ConnectException -> "El servidor rechazó la conexión: ¿la app servidor está abierta en el Dashboard?"
        else -> "Error de conexión: ${e.message ?: e.javaClass.simpleName}"
    }

    // ===================================================================== sincronización

    private fun actualizarPendientes() {
        red.execute {
            val n = cola.cantidad()
            runOnUiThread {
                tvPendientes.text = if (n == 0) "Sin tramas pendientes" else "Tramas pendientes de envío: $n"
                btnReintentar.visibility = if (n == 0) View.GONE else View.VISIBLE
            }
        }
    }

    private fun sincronizarPendientes(manual: Boolean) {
        if (!tienePermisoRedLocal()) return
        val ip = etIpServidor.text.toString().trim()
        if (!REGEX_IPV4.matches(ip)) {
            if (manual) etIpServidor.error = "Ingrese la IP del servidor para sincronizar"
            return
        }
        red.execute {
            val pendientes = cola.obtenerTodas()
            if (pendientes.isEmpty()) return@execute
            runOnUiThread { tvEstadoEnvio.text = "Sincronizando ${pendientes.size} tramas pendientes..." }

            var enviadas = 0
            var error: String? = null
            for (p in pendientes) {
                try {
                    val resp = enviarAlServidor(ip, p.trama)
                    if (resp == "OK" || resp == "ERROR:FORMATO") {
                        // Las inválidas también se quitan: reintentarlas nunca va a funcionar
                        cola.eliminar(p.id)
                        if (resp == "OK") enviadas++
                    } else {
                        error = "El servidor respondió $resp"
                        break
                    }
                } catch (e: Exception) {
                    error = describirError(e)
                    break
                }
            }
            val restantes = cola.cantidad()
            runOnUiThread {
                tvEstadoEnvio.text = if (error == null) {
                    "✓ Sincronización completa: $enviadas tramas enviadas"
                } else {
                    "Sincronización parcial: $enviadas enviadas, $restantes pendientes.\n$error"
                }
                actualizarPendientes()
            }
        }
    }

    // ===================================================================== monitoreo remoto

    private fun consultarEstado(manual: Boolean) {
        val ip = etIpServidor.text.toString().trim()
        if (!REGEX_IPV4.matches(ip) || !hayRed || !tienePermisoRedLocal()) {
            if (manual) tvEstadoInvernadero.text = "Para consultar se necesita WiFi y la IP del servidor."
            return
        }
        if (enviando || consultando) return   // no se cruza con un envío del usuario
        consultando = true
        red.execute {
            val texto = try {
                val resp = enviarAlServidor(ip, "ESTADO")
                if (resp.startsWith("ESTADO")) formatearEstado(resp) else "Respuesta inesperada: $resp"
            } catch (e: Exception) {
                "Sin respuesta del servidor.\n${describirError(e)}"
            }
            consultando = false
            runOnUiThread { tvEstadoInvernadero.text = texto }
        }
    }

    private fun formatearEstado(resp: String): String {
        val c = resp.split("|").mapNotNull { p ->
            val i = p.indexOf(':')
            if (i <= 0) null else p.substring(0, i) to p.substring(i + 1)
        }.toMap()
        val nodo = if (c["NODO"] == "SI") "● Arduino CONECTADO" else "○ Arduino desconectado (datos de la última lectura)"
        val temp = c["TEMP"]?.let { "$it °C" } ?: "--"
        val hum = c["HUM"]?.let { "$it %" } ?: "--"
        val vent = when (c["VENT"]) { "ON" -> "ENCENDIDO"; "OFF" -> "APAGADO"; else -> "--" }
        return "$nodo\n" +
                "Temperatura: $temp   ·   Humedad: $hum\n" +
                "Puerta: ${c["PUERTA"] ?: "--"}\n" +
                "Ventilador: $vent\n" +
                "Última lectura: ${c["HORA"] ?: "--"}"
    }

    // ===================================================================== control del actuador

    private fun enviarComando(comando: String) {
        val ip = leerIp() ?: return
        if (!hayRed) {
            tvEstadoComando.text = "Sin conexión: la orden no se envió"
            return
        }
        cancelado = false
        setEnviando(true)
        tvEstadoComando.text = "Enviando orden $comando..."

        red.execute {
            val mensaje = try {
                when (val resp = enviarAlServidor(ip, "CMD:$comando")) {
                    "OK" -> "✓ Orden $comando entregada al Arduino"
                    "ERROR:SIN_NODO" -> "✗ El servidor no tiene un Arduino conectado"
                    "ERROR:COMANDO" -> "✗ Comando no permitido por el servidor"
                    else -> "✗ Respuesta inesperada: $resp"
                }
            } catch (e: Exception) {
                // Las órdenes NO se guardan en cola: ejecutar una orden vieja más tarde
                // podría ser peligroso (ej. encender un ventilador cuando ya no corresponde).
                if (cancelado) "Orden cancelada" else "✗ ${describirError(e)} (la orden no se guardó)"
            }
            runOnUiThread {
                setEnviando(false)
                tvEstadoComando.text = mensaje
            }
        }
    }
}
