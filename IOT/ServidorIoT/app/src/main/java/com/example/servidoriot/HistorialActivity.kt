package com.example.servidoriot

import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Historial de todo lo que recibió el servidor: datos de sensores, comandos enviados,
 * conexiones/desconexiones del Arduino y tramas rechazadas (auditoría, ISO 27001 A.8.15).
 */
class HistorialActivity : AppCompatActivity() {

    private lateinit var lvHistorial: ListView
    private lateinit var tvResumen: TextView
    private val db by lazy { DatabaseHelper.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_historial)

        lvHistorial = findViewById(R.id.lvHistorial)
        tvResumen = findViewById(R.id.tvResumen)
        lvHistorial.emptyView = findViewById(R.id.tvVacio)

        findViewById<Button>(R.id.btnVolver).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnActualizar).setOnClickListener { cargar() }
        findViewById<Button>(R.id.btnLimpiar).setOnClickListener { confirmarLimpieza() }
    }

    override fun onResume() {
        super.onResume()
        cargar()
    }

    private fun cargar() {
        Thread {
            val registros = db.obtenerHistorial()
            val lineas = registros.map { formatear(it) }
            val datos = registros.count { it.tipo == DatabaseHelper.TIPO_DATO }
            val rechazadas = registros.count { it.tipo == DatabaseHelper.TIPO_RECHAZADA }
            runOnUiThread {
                tvResumen.text = "${registros.size} eventos · $datos lecturas · $rechazadas rechazadas"
                lvHistorial.adapter = ArrayAdapter(this, R.layout.item_historial, lineas)
            }
        }.start()
    }

    private fun formatear(r: DatabaseHelper.Registro): String {
        val cabecera = "${r.fecha}  ·  ${r.tipo}  ·  ${r.origen}"
        val cuerpo = when (r.tipo) {
            DatabaseHelper.TIPO_DATO -> buildString {
                r.temperatura?.let { append("Temp: $it °C   ") }
                r.puerta?.let { append("Puerta: $it") }
                r.detalle?.let { append("\n$it") }
            }
            else -> r.detalle ?: ""
        }
        return "$cabecera\n$cuerpo"
    }

    private fun confirmarLimpieza() {
        AlertDialog.Builder(this)
            .setTitle("Borrar historial")
            .setMessage("Se eliminarán todos los registros guardados. Esta acción no se puede deshacer.")
            .setPositiveButton("Borrar") { _, _ ->
                Thread {
                    db.borrarHistorial()
                    runOnUiThread { cargar() }
                }.start()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
