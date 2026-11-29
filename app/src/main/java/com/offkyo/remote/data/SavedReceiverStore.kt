package com.offkyo.remote.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.offkyo.remote.protocol.Iscp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class SavedReceiver(val host: String, val port: Int, val model: String, val identifier: String)

private val Context.dataStore by preferencesDataStore(name = "offkyo")

/** Remembers the last receiver so the app reconnects straight away on launch. */
class SavedReceiverStore(context: Context) {
    private val store = context.applicationContext.dataStore

    private object Keys {
        val host = stringPreferencesKey("host")
        val port = intPreferencesKey("port")
        val model = stringPreferencesKey("model")
        val id = stringPreferencesKey("identifier")
    }

    val saved: Flow<SavedReceiver?> = store.data.map { p ->
        p[Keys.host]?.let { host ->
            SavedReceiver(host, p[Keys.port] ?: Iscp.DEFAULT_PORT, p[Keys.model].orEmpty(), p[Keys.id].orEmpty())
        }
    }

    suspend fun save(r: SavedReceiver) {
        store.edit {
            it[Keys.host] = r.host
            it[Keys.port] = r.port
            it[Keys.model] = r.model
            it[Keys.id] = r.identifier
        }
    }

    suspend fun clear() {
        store.edit { it.clear() }
    }
}
