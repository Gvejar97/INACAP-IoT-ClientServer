package com.example.servidoriot

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Base de datos local del servidor.
 *  - registros: historial de todo lo que pasa (datos de sensores, comandos, tramas rechazadas).
 *  - usuarios: operadores autorizados. La contraseña NUNCA se guarda en texto plano:
 *    se guarda un hash PBKDF2 con sal aleatoria por usuario.
 *
 * Versión 2: agrega la tabla usuarios y columnas nuevas en registros
 * SIN borrar los datos que ya existían de la versión 1.
 */
class DatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "iot_database.db", null, 2) {

    companion object {
        const val TIPO_DATO = "DATO"
        const val TIPO_COMANDO = "COMANDO"
        const val TIPO_RECHAZADA = "RECHAZADA"
        const val TIPO_CONEXION = "CONEXION"

        // Usuario inicial (se recomienda cambiarlo antes de la demo)
        private const val USUARIO_INICIAL = "admin"
        private const val CLAVE_INICIAL = "Inacap2026!"

        private const val ITERACIONES = 10000
        private const val LARGO_HASH_BITS = 256

        @Volatile private var instancia: DatabaseHelper? = null

        /** Una sola instancia para toda la app: SQLite es seguro entre hilos así. */
        fun get(context: Context): DatabaseHelper =
            instancia ?: synchronized(this) {
                instancia ?: DatabaseHelper(context).also { instancia = it }
            }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE registros (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "temperatura TEXT, " +
                    "puerta TEXT, " +
                    "fecha TIMESTAMP DEFAULT CURRENT_TIMESTAMP, " +
                    "origen TEXT, " +
                    "tipo TEXT DEFAULT 'DATO', " +
                    "detalle TEXT)"
        )
        crearTablaUsuarios(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Migración sin pérdida de datos (antes se hacía DROP TABLE)
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE registros ADD COLUMN origen TEXT")
            db.execSQL("ALTER TABLE registros ADD COLUMN tipo TEXT DEFAULT 'DATO'")
            db.execSQL("ALTER TABLE registros ADD COLUMN detalle TEXT")
            crearTablaUsuarios(db)
        }
    }

    private fun crearTablaUsuarios(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS usuarios (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "usuario TEXT UNIQUE NOT NULL, " +
                    "hash TEXT NOT NULL, " +
                    "sal TEXT NOT NULL)"
        )
        insertarUsuario(db, USUARIO_INICIAL, CLAVE_INICIAL)
    }

    // ---------------------------------------------------------------- usuarios

    private fun insertarUsuario(db: SQLiteDatabase, usuario: String, clave: String) {
        val sal = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val values = ContentValues().apply {
            put("usuario", usuario)
            put("hash", Base64.encodeToString(hashClave(clave, sal), Base64.NO_WRAP))
            put("sal", Base64.encodeToString(sal, Base64.NO_WRAP))
        }
        db.insertWithOnConflict("usuarios", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun validarCredenciales(usuario: String, clave: String): Boolean {
        // Consulta parametrizada (?) para evitar inyección SQL
        val guardado: Pair<String, String>? = readableDatabase.rawQuery(
            "SELECT hash, sal FROM usuarios WHERE usuario = ?", arrayOf(usuario)
        ).use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else null }

        if (guardado == null) {
            // Se calcula un hash igual para no revelar por tiempo si el usuario existe
            hashClave(clave, ByteArray(16))
            return false
        }
        val hashGuardado = Base64.decode(guardado.first, Base64.NO_WRAP)
        val sal = Base64.decode(guardado.second, Base64.NO_WRAP)
        return MessageDigest.isEqual(hashGuardado, hashClave(clave, sal))
    }

    private fun hashClave(clave: String, sal: ByteArray): ByteArray {
        // PBKDF2WithHmacSHA1 está disponible desde Android 7 (minSdk 24 del proyecto)
        val spec = PBEKeySpec(clave.toCharArray(), sal, ITERACIONES, LARGO_HASH_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
    }

    // ---------------------------------------------------------------- historial

    fun insertarRegistro(
        tipo: String,
        origen: String,
        temperatura: String? = null,
        puerta: String? = null,
        detalle: String? = null,
        fechaUtc: String? = null
    ) {
        val values = ContentValues().apply {
            put("tipo", tipo)
            put("origen", origen)
            put("temperatura", temperatura)
            put("puerta", puerta)
            put("detalle", detalle)
            if (fechaUtc != null) put("fecha", fechaUtc)
        }
        writableDatabase.insert("registros", null, values)
    }

    data class Registro(
        val fecha: String,
        val tipo: String,
        val origen: String,
        val temperatura: String?,
        val puerta: String?,
        val detalle: String?
    )

    fun obtenerHistorial(limite: Int = 500): List<Registro> {
        val lista = mutableListOf<Registro>()
        readableDatabase.rawQuery(
            "SELECT datetime(fecha, 'localtime'), IFNULL(tipo,'DATO'), IFNULL(origen,'-'), " +
                    "temperatura, puerta, detalle FROM registros ORDER BY fecha DESC, id DESC LIMIT ?",
            arrayOf(limite.toString())
        ).use { c ->
            while (c.moveToNext()) {
                lista.add(
                    Registro(
                        fecha = c.getString(0) ?: "",
                        tipo = c.getString(1),
                        origen = c.getString(2),
                        temperatura = c.getString(3),
                        puerta = c.getString(4),
                        detalle = c.getString(5)
                    )
                )
            }
        }
        return lista
    }

    fun borrarHistorial() {
        writableDatabase.delete("registros", null, null)
    }
}
