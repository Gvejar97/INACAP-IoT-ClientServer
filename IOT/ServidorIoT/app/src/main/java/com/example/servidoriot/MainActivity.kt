package com.example.servidoriot

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Login del operador.
 *  - Valida contra la tabla usuarios (hash PBKDF2 + sal), no solo "campos no vacíos".
 *  - Control de acceso: tras 3 intentos fallidos se bloquea el ingreso por 30 segundos.
 *  - El mensaje de error es genérico (no dice si falló el usuario o la contraseña).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var etUsuario: EditText
    private lateinit var etContrasena: EditText
    private lateinit var btnIniciarSesion: Button
    private lateinit var tvMensajeLogin: TextView

    private val prefs by lazy { getSharedPreferences("seguridad_login", Context.MODE_PRIVATE) }

    companion object {
        private const val MAX_INTENTOS = 3
        private const val BLOQUEO_MS = 30_000L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUsuario = findViewById(R.id.etUsuario)
        etContrasena = findViewById(R.id.etContrasena)
        btnIniciarSesion = findViewById(R.id.btnIngresar)
        tvMensajeLogin = findViewById(R.id.tvMensajeLogin)

        btnIniciarSesion.setOnClickListener { intentarLogin() }
    }

    private fun intentarLogin() {
        val usuario = etUsuario.text.toString().trim()
        val password = etContrasena.text.toString()

        val restante = msBloqueoRestante()
        if (restante > 0) {
            mostrarMensaje("Demasiados intentos. Espere ${restante / 1000 + 1} s.")
            return
        }

        if (usuario.isEmpty() || password.isEmpty()) {
            mostrarMensaje("Ingrese usuario y contraseña")
            return
        }

        btnIniciarSesion.isEnabled = false
        mostrarMensaje("Verificando...")

        // El hash PBKDF2 es lento a propósito: se calcula fuera del hilo de la interfaz
        Thread {
            val ok = DatabaseHelper.get(this).validarCredenciales(usuario, password)
            runOnUiThread {
                btnIniciarSesion.isEnabled = true
                if (ok) {
                    prefs.edit().putInt("intentos", 0).apply()
                    etContrasena.text.clear()
                    val intent = Intent(this, DashboardActivity::class.java)
                    intent.putExtra(DashboardActivity.EXTRA_OPERADOR, usuario)
                    startActivity(intent)
                    finish()
                } else {
                    registrarFallo()
                }
            }
        }.start()
    }

    private fun registrarFallo() {
        etContrasena.text.clear()
        val intentos = prefs.getInt("intentos", 0) + 1
        if (intentos >= MAX_INTENTOS) {
            // Se usa el reloj desde el arranque (no se puede "saltar" cambiando la hora)
            prefs.edit()
                .putInt("intentos", 0)
                .putLong("bloqueado_hasta", SystemClock.elapsedRealtime() + BLOQUEO_MS)
                .apply()
            mostrarMensaje("Acceso bloqueado por ${BLOQUEO_MS / 1000} s por intentos fallidos.")
        } else {
            prefs.edit().putInt("intentos", intentos).apply()
            mostrarMensaje("Credenciales incorrectas (${MAX_INTENTOS - intentos} intentos restantes)")
        }
    }

    private fun msBloqueoRestante(): Long {
        val hasta = prefs.getLong("bloqueado_hasta", 0L)
        val ahora = SystemClock.elapsedRealtime()
        // Si el teléfono se reinició, elapsedRealtime vuelve a 0: se descarta un bloqueo absurdo
        return if (hasta > ahora && hasta - ahora <= BLOQUEO_MS) hasta - ahora else 0L
    }

    private fun mostrarMensaje(texto: String) {
        tvMensajeLogin.text = texto
    }
}
