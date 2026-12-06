package com.example.core

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dhootaDataStore: DataStore<Preferences> by preferencesDataStore(name = "dhoota_prefs")

data class PersistedUserPrefs(
    val userName: String,
    val setupCompleted: Boolean,
    val sideKeyModeEnabled: Boolean,
    val localNodeId: String,
    val carrierOptedIn: Boolean = false,
    val requestedPermissionScopes: Set<String> = emptySet()
)

class UserPreferencesStore(context: Context) {

    private val appContext: Context = context.applicationContext

    private object Keys {
        val USER_NAME = stringPreferencesKey("user_name")
        val SETUP_COMPLETED = booleanPreferencesKey("setup_completed")
        val SIDE_KEY_MODE = booleanPreferencesKey("side_key_mode")
        val LOCAL_NODE_ID = stringPreferencesKey("local_node_id")
        val CARRIER_OPTED_IN = booleanPreferencesKey("carrier_opted_in")
        val REQUESTED_PERMS = stringSetPreferencesKey("requested_permission_scopes")
    }

    val prefsFlow: Flow<PersistedUserPrefs> = appContext.dhootaDataStore.data.map { prefs ->
        PersistedUserPrefs(
            userName = prefs[Keys.USER_NAME].orEmpty(),
            setupCompleted = prefs[Keys.SETUP_COMPLETED] ?: false,
            sideKeyModeEnabled = prefs[Keys.SIDE_KEY_MODE] ?: false, // OFF by default
            localNodeId = prefs[Keys.LOCAL_NODE_ID].orEmpty(),
            carrierOptedIn = prefs[Keys.CARRIER_OPTED_IN] ?: false, // Explicit user consent required
            requestedPermissionScopes = prefs[Keys.REQUESTED_PERMS].orEmpty()
        )
    }

    suspend fun ensureNodeId(): String {
        val current = appContext.dhootaDataStore.data.first()[Keys.LOCAL_NODE_ID]
        if (!current.isNullOrBlank()) return current
        val created = DhootaProtocol.generateNodeId()
        appContext.dhootaDataStore.edit { prefs ->
            if (prefs[Keys.LOCAL_NODE_ID].isNullOrBlank()) {
                prefs[Keys.LOCAL_NODE_ID] = created
            }
        }
        return appContext.dhootaDataStore.data.first()[Keys.LOCAL_NODE_ID] ?: created
    }

    suspend fun saveUserName(name: String, markSetupDone: Boolean = false) {
        val clean = name.trim()
        appContext.dhootaDataStore.edit { prefs ->
            prefs[Keys.USER_NAME] = clean
            if (markSetupDone) {
                prefs[Keys.SETUP_COMPLETED] = true
            }
        }
    }

    suspend fun setSideKeyMode(enabled: Boolean) {
        appContext.dhootaDataStore.edit { prefs ->
            prefs[Keys.SIDE_KEY_MODE] = enabled
        }
    }

    suspend fun setCarrierOptedIn(optedIn: Boolean) {
        appContext.dhootaDataStore.edit { prefs ->
            prefs[Keys.CARRIER_OPTED_IN] = optedIn
        }
    }

    suspend fun markPermissionScopeRequested(scopeKey: String) {
        appContext.dhootaDataStore.edit { prefs ->
            val current = prefs[Keys.REQUESTED_PERMS].orEmpty()
            prefs[Keys.REQUESTED_PERMS] = current + scopeKey
        }
    }
}
