/**
 * 模块作用：使用 DataStore 持久化蓝牙设备、车辆配置和升级相关偏好。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.electroic.domain.AppSettings
import com.example.electroic.domain.ActivityRecord
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore("vehicle_preferences")

data class StoredVehicle(
    val address: String?,
    val displayName: String,
    val lastConnected: Long?,
    val hasConfirmedUnlockWarning: Boolean,
    val settings: AppSettings,
    val history: List<ActivityRecord>
    ,val hotspotSsid: String
    ,val hotspotPassword: String
    ,val hotspotIp: String
)

class AppPreferences(private val context: Context) {
    private object Keys {
        val address = stringPreferencesKey("bound_address")
        val name = stringPreferencesKey("display_name")
        val lastConnected = longPreferencesKey("last_connected")
        val unlockWarningConfirmed = booleanPreferencesKey("unlock_warning_confirmed")
        val autoUnlock = booleanPreferencesKey("auto_unlock")
        val autoLock = booleanPreferencesKey("auto_lock")
        val threshold = intPreferencesKey("near_threshold")
        val delay = intPreferencesKey("leave_delay")
        val history = stringPreferencesKey("activity_history")
        val hotspotSsid = stringPreferencesKey("hotspot_ssid")
        val hotspotPassword = stringPreferencesKey("hotspot_password")
        val hotspotIp = stringPreferencesKey("hotspot_ip")
    }

    val vehicle: Flow<StoredVehicle> = context.dataStore.data.map { p ->
        StoredVehicle(
            address = p[Keys.address],
            displayName = p[Keys.name] ?: "爱马士 G0",
            lastConnected = p[Keys.lastConnected],
            hasConfirmedUnlockWarning = p[Keys.unlockWarningConfirmed] ?: false,
                settings = AppSettings(
                autoUnlock = p[Keys.autoUnlock] ?: false,
                autoLock = p[Keys.autoLock] ?: true,
                nearThreshold = p[Keys.threshold] ?: -70,
                leaveDelaySeconds = p[Keys.delay] ?: 10
            ),
            history = parseHistory(p[Keys.history])
            ,hotspotSsid = p[Keys.hotspotSsid] ?: ""
            ,hotspotPassword = SecretCipher.decrypt(p[Keys.hotspotPassword] ?: "")
            ,hotspotIp = p[Keys.hotspotIp] ?: ""
        )
    }

    /** 保存绑定设备地址，并作为后续自动重连的目标。 */
    suspend fun bind(address: String) = context.dataStore.edit { it[Keys.address] = address }
    /** 清除所有设备级配置和历史，恢复为首次绑定状态。 */
    suspend fun removeDevice() = context.dataStore.edit {
        it.remove(Keys.address)
        it.remove(Keys.name)
        it.remove(Keys.lastConnected)
        it.remove(Keys.unlockWarningConfirmed)
        it.remove(Keys.autoUnlock)
        it.remove(Keys.autoLock)
        it.remove(Keys.threshold)
        it.remove(Keys.delay)
        it.remove(Keys.history)
        it.remove(Keys.hotspotSsid)
        it.remove(Keys.hotspotPassword)
        it.remove(Keys.hotspotIp)
    }
    /** 保存最近一次成功连接时间，用于详情页展示。 */
    suspend fun setLastConnected(value: Long) = context.dataStore.edit { it[Keys.lastConnected] = value }
    /** 保存设备名称；输入为空时使用默认车辆名称。 */
    suspend fun setName(value: String) = context.dataStore.edit { it[Keys.name] = value.trim().ifEmpty { "爱马士 G0" } }
    /** 记录用户已经确认解锁风险，后续可以减少重复提示。 */
    suspend fun confirmUnlockWarning() = context.dataStore.edit { it[Keys.unlockWarningConfirmed] = true }
    /** 保存靠近车辆时自动解锁的开关。 */
    suspend fun setAutoUnlock(value: Boolean) = context.dataStore.edit { it[Keys.autoUnlock] = value }
    /** 保存离开车辆后自动上锁的开关。 */
    suspend fun setAutoLock(value: Boolean) = context.dataStore.edit { it[Keys.autoLock] = value }
    /** 保存自动解锁使用的蓝牙信号阈值。 */
    suspend fun setThreshold(value: Int) = context.dataStore.edit { it[Keys.threshold] = value }
    /** 保存离开延迟时间，避免短暂信号波动立即触发上锁。 */
    suspend fun setDelay(value: Int) = context.dataStore.edit { it[Keys.delay] = value }
    suspend fun saveHotspot(ssid: String, password: String) = context.dataStore.edit {
        it[Keys.hotspotSsid] = ssid.trim()
        it[Keys.hotspotPassword] = SecretCipher.encrypt(password)
    }

    suspend fun saveHotspotIp(ip: String) = context.dataStore.edit {
        it[Keys.hotspotIp] = ip.trim()
    }

    suspend fun recordEvent(type: String, detail: String) = context.dataStore.edit { prefs ->
        val records = parseHistory(prefs[Keys.history]).toMutableList()
        records += ActivityRecord(System.currentTimeMillis(), type, detail)
        prefs[Keys.history] = encodeHistory(records.takeLast(200))
    }

    suspend fun deleteHistoryOlderThan(days: Int) = context.dataStore.edit { prefs ->
        if (days <= 0) return@edit
        val cutoff = System.currentTimeMillis() - days * 24L * 60L * 60L * 1000L
        prefs[Keys.history] = encodeHistory(parseHistory(prefs[Keys.history]).filter { it.timestamp >= cutoff })
    }

    suspend fun clearHistory() = context.dataStore.edit { it.remove(Keys.history) }

    private fun parseHistory(raw: String?): List<ActivityRecord> = runCatching {
        val array = JSONArray(raw ?: "[]")
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                add(ActivityRecord(item.optLong("timestamp"), item.optString("type"), item.optString("detail")))
            }
        }.sortedByDescending { it.timestamp }
    }.getOrDefault(emptyList())

    private fun encodeHistory(records: List<ActivityRecord>): String = JSONArray().apply {
        records.forEach { put(JSONObject().apply { put("timestamp", it.timestamp); put("type", it.type); put("detail", it.detail) }) }
    }.toString()
}
