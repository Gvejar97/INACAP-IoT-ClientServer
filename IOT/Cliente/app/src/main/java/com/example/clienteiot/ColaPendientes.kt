package com.example.clienteiot

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Almacenamiento temporal de tramas que no se pudieron enviar (sin WiFi o servidor caído).
 * Cuando vuelve la conexión, la app las reenvía en orden y las borra al recibir "OK".
 */
class ColaPendientes(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "cliente_cola.db", null, 1) {

    companion object {
        private const val MAXIMO = 200   // evita llenar el teléfono si el servidor nunca vuelve
    }

    data class Pendiente(val id: Long, val trama: String)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE pendientes (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "trama TEXT NOT NULL, " +
                    "creada TIMESTAMP DEFAULT CURRENT_TIMESTAMP)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Sin cambios de esquema por ahora
    }

    @Synchronized
    fun agregar(trama: String) {
        val db = writableDatabase
        db.insert("pendientes", null, ContentValues().apply { put("trama", trama) })
        // Si se supera el máximo, se descartan las más antiguas
        db.execSQL(
            "DELETE FROM pendientes WHERE id NOT IN " +
                    "(SELECT id FROM pendientes ORDER BY id DESC LIMIT $MAXIMO)"
        )
    }

    @Synchronized
    fun obtenerTodas(): List<Pendiente> {
        val lista = mutableListOf<Pendiente>()
        readableDatabase.rawQuery("SELECT id, trama FROM pendientes ORDER BY id ASC", null).use { c ->
            while (c.moveToNext()) lista.add(Pendiente(c.getLong(0), c.getString(1)))
        }
        return lista
    }

    @Synchronized
    fun eliminar(id: Long) {
        writableDatabase.delete("pendientes", "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun cantidad(): Int {
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM pendientes", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }
}
