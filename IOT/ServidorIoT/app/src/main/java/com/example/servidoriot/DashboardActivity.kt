package com.example.servidoriot

import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.activity.result.contract.ActivityResultContracts
import android.provider.Settings
import android.os.Build
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Panel del servidor (hub IoT).
 *
 * Protocolo (cada línea viaja cifrada con CryptoUtil):
 *   Arduino  -> servidor : "ID:ARDUINO"                (se identifica al conectar; la conexión queda abierta)
 *   Arduino  -> servidor : "TEMP:24.5|PUERTA:Cerrada|VENT:OFF"   (cada pocos segundos)
 *   Arduino  -> servidor : "ACK:VENT:ON"               (confirma que ejecutó un comando)
 *   servidor -> Arduino  : "VENT:ON" / "VENT:OFF"      (órdenes al actuador)
 *   Cliente  -> servidor : "TEMP:..|PUERTA:..|TS:..."  o  "CMD:VENT:ON"   (conexión corta)
 *   servidor -> Cliente  : "OK" o "ERROR:<motivo>"     (confirmación real de recepción)
 */
class DashboardActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPERADOR = "operador"
        private const val PUERTO = 8888
        private const val TIMEOUT_CONEXION_MS = 20_000      // si un nodo no envía nada en 20 s, se da por caído
        private const val MAX_CONEXIONES = 10               // evita que lo saturen con conexiones
        private const val MAX_LARGO_TRAMA = 1024
        private const val TEMP_ALTA = 30.0                  // umbral de alerta en °C
        private const val INTERVALO_REVISION_RED_MS = 3_000L

        /** Lista blanca: el servidor solo reenvía estos comandos al Arduino. */
        val COMANDOS_PERMITIDOS = setOf("VENT:ON", "VENT:OFF")
    }

    // Vistas
    private lateinit var tvBannerRed: TextView
    private lateinit var tvIpServidor: TextView
    private lateinit var tvEstadoServidor: TextView
    private lateinit var tvEstadoNodo: TextView
    private lateinit var tvTemperatura: TextView
    private lateinit var tvEstadoPuerta: TextView
    private lateinit var tvUltimaLectura: TextView
    private lateinit var tvAlerta: TextView
    private lateinit var tvEstadoVentilador: TextView
    private lateinit var btnVentOn: Button
    private lateinit var btnVentOff: Button
    private lateinit var btnSimularEnvio: Button
    private lateinit var btnHistorial: Button
    private lateinit var btnCerrarSesion: Button

    // Red
    @Volatile private var servidorActivo = true
    private var serverSocket: ServerSocket? = null
    private val conexiones = CopyOnWriteArrayList<Conexion>()
    private val ejecutorEnvio = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val db by lazy { DatabaseHelper.get(this) }
    private var operador = "operador"

    // Último estado conocido del invernadero (lo consulta la app Cliente con "ESTADO")
    @Volatile private var ultTemp: String? = null
    @Volatile private var ultHum: String? = null
    @Volatile private var ultPuerta: String? = null
    @Volatile private var ultVent: String? = null
    @Volatile private var ultHora: String? = null

    /** Una conexión TCP abierta (Arduino o app cliente). */
    private class Conexion(val socket: Socket) {
        private val writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8), true)
        val ip: String = socket.inetAddress?.hostAddress ?: "?"
        @Volatile var esNodo = false

        fun enviar(texto: String): Boolean = synchronized(this) {
            writer.println(texto)
            !writer.checkError()
        }

        fun cerrar() {
            try { socket.close() } catch (e: Exception) { }
        }
    }

    // ===================================================================== ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dashboard)

        operador = intent.getStringExtra(EXTRA_OPERADOR) ?: "operador"

        tvBannerRed = findViewById(R.id.tvBannerRed)
        tvIpServidor = findViewById(R.id.tvIpServidor)
        tvEstadoServidor = findViewById(R.id.tvEstadoServidor)
        tvEstadoNodo = findViewById(R.id.tvEstadoNodo)
        tvTemperatura = findViewById(R.id.tvTemperatura)
        tvEstadoPuerta = findViewById(R.id.tvEstadoPuerta)
        tvUltimaLectura = findViewById(R.id.tvUltimaLectura)
        tvAlerta = findViewById(R.id.tvAlerta)
        tvEstadoVentilador = findViewById(R.id.tvEstadoVentilador)
        btnVentOn = findViewById(R.id.btnVentOn)
        btnVentOff = findViewById(R.id.btnVentOff)
        btnSimularEnvio = findViewById(R.id.btnSimularEnvio)
        btnHistorial = findViewById(R.id.btnHistorial)
        btnCerrarSesion = findViewById(R.id.btnCerrarSesion)

        findViewById<TextView>(R.id.tvOperador).text = "Operador: $operador"

        btnSimularEnvio.setOnClickListener {
            Thread { procesarTrama("TEMP:25.0|PUERTA:Abierta", "SIMULADO") }.start()
        }
        btnVentOn.setOnClickListener { enviarComandoDesdeServidor("VENT:ON") }
        btnVentOff.setOnClickListener { enviarComandoDesdeServidor("VENT:OFF") }
        btnHistorial.setOnClickListener { startActivity(Intent(this, HistorialActivity::class.java)) }
        btnCerrarSesion.setOnClickListener { confirmarCierreSesion() }

        // Botón "atrás" del teléfono: pide confirmación en vez de salir de golpe
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmarCierreSesion()
        })

        tvBannerRed.setOnClickListener { if (!tienePermisoRedLocal()) solicitarPermisoRedLocal() }

        actualizarEstadoNodo()
        actualizarEstadoRed()
        registrarMonitorDeRed()
        solicitarPermisoRedLocal()
        handler.post(revisionPeriodica)
        iniciarServidorTcp()
    }

    override fun onDestroy() {
        super.onDestroy()
        servidorActivo = false
        handler.removeCallbacksAndMessages(null)
        networkCallback?.let { cb ->
            try { connectivityManager?.unregisterNetworkCallback(cb) } catch (e: Exception) { }
        }
        try { serverSocket?.close() } catch (e: Exception) { }
        conexiones.forEach { it.cerrar() }
        conexiones.clear()
        ejecutorEnvio.shutdownNow()
    }

    private fun confirmarCierreSesion() {
        AlertDialog.Builder(this)
            .setTitle("Cerrar sesión")
            .setMessage("Se detendrá el servidor y el Arduino quedará desconectado. ¿Desea continuar?")
            .setPositiveButton("Cerrar sesión") { _, _ ->
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ===================================================================== estado de la red

    /** Avisa al instante cuando se pierde o recupera la red. */
    private fun registrarMonitorDeRed() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { runOnUiThread { actualizarEstadoRed() } }
            override fun onLost(network: Network) { runOnUiThread { actualizarEstadoRed() } }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) { }
    }

    /** Además del callback, se revisa cada 3 s (detecta también encender/apagar el hotspot). */
    private val revisionPeriodica = object : Runnable {
        override fun run() {
            actualizarEstadoRed()
            handler.postDelayed(this, INTERVALO_REVISION_RED_MS)
        }
    }

    private fun actualizarEstadoRed() {
        if (!tienePermisoRedLocal()) {
            tvBannerRed.text = "⚠ FALTA EL PERMISO DE RED LOCAL: Android bloquea las conexiones. Toque aquí para concederlo."
            tvBannerRed.visibility = View.VISIBLE
            return
        }
        val ip = obtenerIpLocal()
        if (ip != null) {
            tvIpServidor.text = "IP Servidor: $ip  (puerto $PUERTO)"
            tvBannerRed.visibility = View.GONE
        } else {
            tvIpServidor.text = "IP Servidor: sin red local"
            tvBannerRed.text = "⚠ SIN WIFI NI HOTSPOT: el servidor no puede recibir datos ni controlar el Arduino"
            tvBannerRed.visibility = View.VISIBLE
        }
    }

    /**
     * IP del teléfono en la red local (WiFi o hotspot propio).
     * Se ignoran las interfaces de datos móviles porque desde ahí el Arduino no puede llegar.
     */
    private fun obtenerIpLocal(): String? {
        return try {
            val prefijosLocales = listOf("wlan", "ap", "swlan", "softap", "eth")
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.filter { intf -> intf.isUp && !intf.isLoopback && prefijosLocales.any { intf.name.startsWith(it) } }
                ?.sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                ?.flatMap { it.inetAddresses.toList() }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
        } catch (e: Exception) {
            null
        }
    }


    // ===================================================================== permiso de red local

    /**
     * Android 17 bloquea por defecto el tráfico a la red local (WiFi/hotspot) para apps con
     * targetSdk 37, a menos que el usuario conceda ACCESS_LOCAL_NETWORK en tiempo de ejecución.
     */
    private val permisoRedLocal = "android.permission.ACCESS_LOCAL_NETWORK"

    private val lanzadorPermisoRedLocal =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { actualizarEstadoRed() }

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

    // ===================================================================== servidor TCP

    private fun iniciarServidorTcp() {
        Thread {
            try {
                serverSocket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PUERTO))
                }
                actualizarEstadoServidor()

                while (servidorActivo) {
                    val cliente = try {
                        serverSocket?.accept() ?: break
                    } catch (e: Exception) {
                        if (!servidorActivo) break else continue
                    }

                    if (conexiones.size >= MAX_CONEXIONES) {
                        try { cliente.close() } catch (e: Exception) { }
                        continue
                    }
                    // Un hilo por conexión: así el Arduino puede quedar conectado
                    // mientras la app cliente envía sus tramas en paralelo.
                    Thread { atenderConexion(Conexion(cliente)) }.start()
                }
            } catch (e: Exception) {
                runOnUiThread { tvEstadoServidor.text = "Error: puerto $PUERTO ocupado o sin permisos" }
            }
        }.start()
    }

    private fun atenderConexion(con: Conexion) {
        conexiones.add(con)
        actualizarEstadoServidor()
        try {
            con.socket.soTimeout = TIMEOUT_CONEXION_MS
            val reader = BufferedReader(InputStreamReader(con.socket.getInputStream(), Charsets.UTF_8))

            while (servidorActivo) {
                val linea = reader.readLine() ?: break
                if (linea.isBlank()) continue
                if (linea.length > MAX_LARGO_TRAMA) {
                    db.insertarRegistro(DatabaseHelper.TIPO_RECHAZADA, con.ip, detalle = "Trama demasiado larga")
                    break
                }

                val plano = CryptoUtil.descifrar(linea)
                    ?: if (CryptoUtil.PERMITIR_TEXTO_PLANO) linea.trim() else null

                if (plano == null) {
                    db.insertarRegistro(
                        DatabaseHelper.TIPO_RECHAZADA, con.ip,
                        detalle = "Trama sin cifrar o alterada (falló verificación HMAC)"
                    )
                    con.enviar(CryptoUtil.cifrar("ERROR:CIFRADO"))
                    continue
                }

                procesarLinea(con, plano)
            }
        } catch (e: SocketTimeoutException) {
            if (con.esNodo) {
                db.insertarRegistro(
                    DatabaseHelper.TIPO_CONEXION, "ARDUINO ${con.ip}",
                    detalle = "Sin datos por ${TIMEOUT_CONEXION_MS / 1000} s: conexión cerrada"
                )
            }
        } catch (e: Exception) {
            // conexión cortada por el otro lado
        } finally {
            cerrarConexion(con)
        }
    }

    private fun procesarLinea(con: Conexion, plano: String) {
        when {
            plano == "ID:ARDUINO" -> {
                con.esNodo = true
                db.insertarRegistro(DatabaseHelper.TIPO_CONEXION, "ARDUINO ${con.ip}", detalle = "Nodo conectado")
                actualizarEstadoNodo()
            }

            plano == "PING" -> { /* latido: solo mantiene viva la conexión */ }

            plano == "ESTADO" -> {
                // Monitoreo remoto: la app Cliente pide el último estado conocido
                con.enviar(CryptoUtil.cifrar(armarEstado()))
            }

            plano.startsWith("ACK:") -> {
                val comando = plano.removePrefix("ACK:")
                if (comando == "VENT:ON" || comando == "VENT:OFF") ultVent = comando.removePrefix("VENT:")
                runOnUiThread { mostrarEstadoVentilador(comando, confirmado = true) }
            }

            plano.startsWith("CMD:") -> {
                // Comando que llega desde la app cliente: se valida y se reenvía al Arduino
                val comando = plano.removePrefix("CMD:").trim().uppercase(Locale.ROOT)
                if (comando !in COMANDOS_PERMITIDOS) {
                    db.insertarRegistro(DatabaseHelper.TIPO_RECHAZADA, "CLIENTE ${con.ip}", detalle = "Comando no permitido: $comando")
                    con.enviar(CryptoUtil.cifrar("ERROR:COMANDO"))
                    return
                }
                val enviados = reenviarANodos(comando)
                db.insertarRegistro(
                    DatabaseHelper.TIPO_COMANDO, "CLIENTE ${con.ip}",
                    detalle = if (enviados > 0) comando else "$comando (no enviado: sin Arduino)"
                )
                con.enviar(CryptoUtil.cifrar(if (enviados > 0) "OK" else "ERROR:SIN_NODO"))
                if (enviados > 0) runOnUiThread { mostrarEstadoVentilador(comando, confirmado = false) }
            }

            else -> {
                val origen = if (con.esNodo) "ARDUINO" else "CLIENTE ${con.ip}"
                val ok = procesarTrama(plano, origen)
                // El Arduino no necesita respuesta (ahorra energía y tráfico); la app cliente sí
                if (!con.esNodo) con.enviar(CryptoUtil.cifrar(if (ok) "OK" else "ERROR:FORMATO"))
            }
        }
    }

    private fun cerrarConexion(con: Conexion) {
        con.cerrar()
        if (conexiones.remove(con)) {
            if (con.esNodo) {
                db.insertarRegistro(DatabaseHelper.TIPO_CONEXION, "ARDUINO ${con.ip}", detalle = "Nodo desconectado")
                actualizarEstadoNodo()
            }
            actualizarEstadoServidor()
        }
    }

    /** Envía un comando cifrado a todos los Arduino conectados. Llamar fuera del hilo de UI. */
    private fun reenviarANodos(comando: String): Int {
        val cifrado = CryptoUtil.cifrar(comando)
        var enviados = 0
        for (c in conexiones) {
            if (!c.esNodo) continue
            if (c.enviar(cifrado)) enviados++ else cerrarConexion(c)
        }
        return enviados
    }

    private fun enviarComandoDesdeServidor(comando: String) {
        ejecutorEnvio.execute {
            val enviados = reenviarANodos(comando)
            db.insertarRegistro(
                DatabaseHelper.TIPO_COMANDO, "SERVIDOR ($operador)",
                detalle = if (enviados > 0) comando else "$comando (no enviado: sin Arduino)"
            )
            runOnUiThread {
                if (enviados > 0) {
                    mostrarEstadoVentilador(comando, confirmado = false)
                } else {
                    Toast.makeText(this, "No hay Arduino conectado", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ===================================================================== tramas de datos

    /**
     * Valida e interpreta una trama "CLAVE:valor|CLAVE:valor".
     * Claves: TEMP (°C), PUERTA (Abierta/Cerrada), VENT (ON/OFF) y TS (hora de captura, opcional).
     * Debe venir al menos TEMP o PUERTA, y todo lo que venga debe ser válido.
     * Se ejecuta fuera del hilo de UI.
     */
    private fun procesarTrama(data: String, origen: String): Boolean {
        val campos = data.split("|").mapNotNull { parte ->
            val i = parte.indexOf(':')
            if (i <= 0) null else parte.substring(0, i).trim().uppercase(Locale.ROOT) to parte.substring(i + 1).trim()
        }.toMap()

        val tempTexto = campos["TEMP"]
        val puertaTexto = campos["PUERTA"]

        val temp = tempTexto?.toDoubleOrNull()
        val puerta = puertaTexto?.let { normalizarPuerta(it) }

        val tempInvalida = tempTexto != null && (temp == null || temp < -40.0 || temp > 85.0)
        val puertaInvalida = puertaTexto != null && puerta == null
        if ((tempTexto == null && puertaTexto == null) || tempInvalida || puertaInvalida) {
            db.insertarRegistro(DatabaseHelper.TIPO_RECHAZADA, origen, detalle = "Formato inválido: ${data.take(60)}")
            return false
        }

        // TS = hora en que se capturó el dato (si venía de la cola sin conexión del cliente)
        var fechaUtc: String? = null
        var diferida = false
        campos["TS"]?.toLongOrNull()?.let { ts ->
            val ahora = System.currentTimeMillis()
            if (ts in (ahora - 7L * 24 * 3600 * 1000)..(ahora + 5 * 60 * 1000)) {
                fechaUtc = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .format(Date(ts))
                diferida = ahora - ts > 60_000
            }
        }

        val tempGuardada = temp?.let { String.format(Locale.US, "%.1f", it) }
        val hum = campos["HUM"]?.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }
        val humGuardada = hum?.let { String.format(Locale.US, "%.0f", it) }
        db.insertarRegistro(
            DatabaseHelper.TIPO_DATO, origen,
            temperatura = tempGuardada,
            puerta = puerta,
            detalle = if (diferida) "Enviada en diferido (estaba sin conexión)" else null,
            fechaUtc = fechaUtc
        )

        // Un dato atrasado se guarda en el historial pero no se muestra como "actual"
        if (!diferida) {
            val vent = campos["VENT"]?.uppercase(Locale.ROOT)
            if (tempGuardada != null) ultTemp = tempGuardada
            if (humGuardada != null) ultHum = humGuardada
            if (puerta != null) ultPuerta = puerta
            if (vent == "ON" || vent == "OFF") ultVent = vent
            ultHora = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            runOnUiThread {
                if (tempGuardada != null) {
                    tvTemperatura.text = "Temperatura: $tempGuardada °C" +
                            (humGuardada?.let { "  ·  Humedad: $it %" } ?: "")
                    if (temp!! >= TEMP_ALTA) {
                        tvAlerta.text = "⚠ Temperatura alta (≥ ${TEMP_ALTA.toInt()} °C)"
                        tvAlerta.visibility = View.VISIBLE
                    } else {
                        tvAlerta.visibility = View.GONE
                    }
                }
                if (puerta != null) tvEstadoPuerta.text = "Puerta: $puerta"
                if (vent == "ON" || vent == "OFF") mostrarEstadoVentilador("VENT:$vent", confirmado = true)
                val hora = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                tvUltimaLectura.text = "Última lectura: $hora · $origen"
            }
        }
        return true
    }

    /** Respuesta a "ESTADO": ESTADO|NODO:SI|TEMP:24.5|HUM:40|PUERTA:Cerrada|VENT:OFF|HORA:15:20:01 */
    private fun armarEstado(): String {
        val nodo = conexiones.any { it.esNodo }
        val partes = mutableListOf("ESTADO", "NODO:" + (if (nodo) "SI" else "NO"))
        ultTemp?.let { partes.add("TEMP:$it") }
        ultHum?.let { partes.add("HUM:$it") }
        ultPuerta?.let { partes.add("PUERTA:$it") }
        ultVent?.let { partes.add("VENT:$it") }
        ultHora?.let { partes.add("HORA:$it") }
        return partes.joinToString("|")
    }

    private fun normalizarPuerta(valor: String): String? = when (valor.trim().lowercase(Locale.ROOT)) {
        "abierta", "abierto", "open", "1" -> "Abierta"
        "cerrada", "cerrado", "closed", "0" -> "Cerrada"
        else -> null
    }

    // ===================================================================== UI auxiliar

    private fun actualizarEstadoServidor() {
        val total = conexiones.size
        runOnUiThread {
            tvEstadoServidor.text = "Servidor escuchando en puerto $PUERTO · conexiones activas: $total"
        }
    }

    private fun actualizarEstadoNodo() {
        val nodo = conexiones.firstOrNull { it.esNodo }
        runOnUiThread {
            if (nodo != null) {
                tvEstadoNodo.text = "● Arduino CONECTADO (${nodo.ip})"
                tvEstadoNodo.setTextColor(Color.parseColor("#2E7D32"))
            } else {
                tvEstadoNodo.text = "○ Arduino desconectado"
                tvEstadoNodo.setTextColor(Color.parseColor("#9E9E9E"))
            }
        }
    }

    private fun mostrarEstadoVentilador(comando: String, confirmado: Boolean) {
        val estado = if (comando.endsWith("ON")) "ENCENDIDO" else "APAGADO"
        tvEstadoVentilador.text =
            if (confirmado) "Ventilador: $estado ✓" else "Ventilador: $estado (esperando confirmación del Arduino)"
    }
}
