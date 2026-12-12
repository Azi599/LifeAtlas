package com.lifeatlas.app

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray

data class QuickRecordConfig(
    val enabled: Boolean = true,
    val customized: Boolean = false,
    val selectedIds: List<String> = emptyList()
)

internal class QuickRecordStore(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    fun load(): QuickRecordConfig {
        val enabled = prefs.getBoolean(KEY_ENABLED, true)
        val customized = prefs.getBoolean(KEY_CUSTOMIZED, false)
        val rawIds = prefs.getString(KEY_SELECTED_IDS, null)
        val selectedIds = parseIdList(rawIds)
        return QuickRecordConfig(
            enabled = enabled,
            customized = customized,
            selectedIds = selectedIds
        )
    }

    fun ensureMigratedToDatabase(db: android.database.sqlite.SQLiteDatabase) {
        if (db.isReadOnly) return
        val existingCount = db.rawQuery(
            "SELECT COUNT(*) FROM atlas_preferences WHERE key IN (?, ?, ?)",
            arrayOf(
                DataLogicContracts.PREF_QUICK_RECORD_ENABLED,
                DataLogicContracts.PREF_QUICK_RECORD_CUSTOMIZED,
                DataLogicContracts.PREF_QUICK_RECORD_SELECTED_IDS
            )
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        if (existingCount >= 3) return
        val legacy = load()
        val t = now()
        fun insertPrefIfAbsent(key: String, value: String, label: String) {
            val cv = android.content.ContentValues().apply {
                put("id", key)
                put("key", key)
                put("value", value)
                put("label", label)
                put("updated_at", t)
            }
            db.insertWithOnConflict("atlas_preferences", null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE)
        }
        insertPrefIfAbsent(DataLogicContracts.PREF_QUICK_RECORD_ENABLED, legacy.enabled.toString(), "快捷记录栏开关")
        insertPrefIfAbsent(DataLogicContracts.PREF_QUICK_RECORD_CUSTOMIZED, legacy.customized.toString(), "快捷记录自定义状态")
        insertPrefIfAbsent(DataLogicContracts.PREF_QUICK_RECORD_SELECTED_IDS, JSONArray(legacy.selectedIds).toString(), "快捷记录自选项")
    }

    fun ensureMigratedToAtlasStore(store: AtlasStore) {
        ensureMigratedToDatabase(store.writableDatabase)
    }

    fun loadFromAtlasStore(store: AtlasStore): QuickRecordConfig {
        runCatching { ensureMigratedToAtlasStore(store) }
        val dbEnabled = store.preference(DataLogicContracts.PREF_QUICK_RECORD_ENABLED)
        val dbCustomized = store.preference(DataLogicContracts.PREF_QUICK_RECORD_CUSTOMIZED)
        val dbSelected = store.preference(DataLogicContracts.PREF_QUICK_RECORD_SELECTED_IDS)
        val enabled = when (dbEnabled?.lowercase()) {
            "false", "0" -> false
            else -> true
        }
        val customized = when (dbCustomized?.lowercase()) {
            "true", "1" -> true
            else -> false
        }
        val selectedIds = if (customized) parseIdList(dbSelected) else emptyList()
        val resolved = QuickRecordConfig(enabled = enabled, customized = customized, selectedIds = selectedIds)
        syncToSharedPreferences(resolved)
        return resolved
    }

    fun syncToSharedPreferences(config: QuickRecordConfig) {
        prefs.edit().apply {
            putBoolean(KEY_ENABLED, config.enabled)
            putBoolean(KEY_CUSTOMIZED, config.customized)
            if (config.customized) {
                putString(KEY_SELECTED_IDS, JSONArray(config.selectedIds).toString())
            } else {
                remove(KEY_SELECTED_IDS)
            }
        }.commit()
    }

    fun setEnabled(enabled: Boolean): QuickRecordConfig {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).commit()
        return load()
    }

    fun setSelectedIds(ids: List<String>): QuickRecordConfig {
        val cleaned = ids.map(String::trim).filter(String::isNotBlank).distinct()
        prefs.edit()
            .putBoolean(KEY_CUSTOMIZED, true)
            .putString(KEY_SELECTED_IDS, JSONArray(cleaned).toString())
            .commit()
        return load()
    }

    fun clearSelections(): QuickRecordConfig = setSelectedIds(emptyList())

    fun resetToRecommended(): QuickRecordConfig {
        prefs.edit()
            .putBoolean(KEY_CUSTOMIZED, false)
            .remove(KEY_SELECTED_IDS)
            .commit()
        return load()
    }

    companion object {
        private const val PREFS_NAME = "atlas_quick_record"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_CUSTOMIZED = "customized"
        private const val KEY_SELECTED_IDS = "selected_ids"

        internal fun parseIdList(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    arr.optString(i).takeIf(String::isNotBlank)
                }.distinct()
            }.getOrDefault(emptyList())
        }
    }
}

/**
 * 快捷记录自动推荐单一真相源：首页自动推荐展示与管理弹窗默认勾选严格共享同一过滤口径
 * （例如自动推荐默认排除 role="balance" 账户余额快照，但用户仍可在管理面板手动勾选）。
 */
internal fun recommendedQuickChoices(
    allAvailable: List<Pair<String, String>>,
    excludedAutoIds: Set<String> = emptySet()
): List<Pair<String, String>> =
    if (excludedAutoIds.isEmpty()) allAvailable else allAvailable.filterNot { it.first in excludedAutoIds }

/**
 * 解析当前应在输入页快捷栏展示的项目。
 * - 关闭开关时返回空列表；
 * - 用户显式自定义后（包括显式清空），严格遵守用户选择并自动剔除已归档/删除项，绝不静默补回自动推荐；
 * - 未自定义时返回与管理面板完全一致的自动推荐列表。
 */
internal fun resolveQuickChoices(
    allAvailable: List<Pair<String, String>>,
    config: QuickRecordConfig,
    excludedAutoIds: Set<String> = emptySet()
): List<Pair<String, String>> {
    if (!config.enabled) return emptyList()
    if (!config.customized) return recommendedQuickChoices(allAvailable, excludedAutoIds)
    if (config.selectedIds.isEmpty()) return emptyList()
    val byId = allAvailable.toMap()
    return config.selectedIds.mapNotNull { id -> byId[id]?.let { label -> id to label } }
}

/**
 * 返回当前配置面板应勾选的 ID 列表（未自定义时默认勾选与首页完全一致的自动推荐前几项，便于用户增减）。
 */
internal fun initialCheckedQuickIds(
    allAvailable: List<Pair<String, String>>,
    config: QuickRecordConfig,
    autoLimit: Int = 3,
    excludedAutoIds: Set<String> = emptySet()
): List<String> {
    val validIds = allAvailable.map { it.first }.toSet()
    return if (config.customized) {
        config.selectedIds.filter { it in validIds }
    } else {
        recommendedQuickChoices(allAvailable, excludedAutoIds).take(autoLimit).map { it.first }
    }
}

internal fun quickRecordSummary(
    config: QuickRecordConfig,
    allAvailable: List<Pair<String, String>>,
    excludedAutoIds: Set<String> = emptySet()
): String {
    if (!config.enabled) return "已关闭"
    val validIds = allAvailable.map { it.first }.toSet()
    if (config.customized) {
        val count = config.selectedIds.count { it in validIds }
        return if (count == 0) "已清空" else "已选 $count 项"
    }
    return if (recommendedQuickChoices(allAvailable, excludedAutoIds).isEmpty()) "暂无可用项" else "自动推荐"
}

@Composable
internal fun QuickRecordConfigContent(
    config: QuickRecordConfig,
    allAvailable: List<Pair<String, String>>,
    onToggleEnabled: (Boolean) -> Unit,
    onSaveSelected: (List<String>) -> Unit,
    onResetRecommended: () -> Unit,
    modifier: Modifier = Modifier,
    excludedAutoIds: Set<String> = emptySet()
) {
    val colors = MaterialTheme.colorScheme
    val checkedIds = remember(config, allAvailable, excludedAutoIds) {
        initialCheckedQuickIds(allAvailable, config, excludedAutoIds = excludedAutoIds)
    }
    val checkedSet = remember(checkedIds) { checkedIds.toSet() }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag("quick-record-switch")
                .toggleable(value = config.enabled, role = Role.Switch, onValueChange = onToggleEnabled)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("在输入页显示快捷记录", style = MaterialTheme.typography.bodyLarge)
                Text(
                    quickRecordSummary(config, allAvailable, excludedAutoIds),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            Switch(
                checked = config.enabled,
                onCheckedChange = null
            )
        }

        HorizontalDivider(color = colors.outlineVariant)

        if (allAvailable.isEmpty()) {
            Text(
                "暂无可用于快捷记录的简单指标",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant
            )
        } else {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (config.customized) "已选 ${checkedIds.size} 项" else "当前为自动推荐，可自选增减",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (checkedIds.isNotEmpty() || !config.customized) {
                        TextButton(onClick = { onSaveSelected(emptyList()) }) {
                            Text("清空")
                        }
                    }
                    if (config.customized) {
                        TextButton(onClick = onResetRecommended) {
                            Text("恢复推荐")
                        }
                    }
                }
            }

            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 300.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                items(allAvailable, key = { it.first }) { (id, label) ->
                    val checked = id in checkedSet
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(value = checked, role = Role.Checkbox) { isChecked ->
                                val next = if (isChecked) (checkedIds + id).distinct()
                                else checkedIds.filterNot { it == id }
                                onSaveSelected(next)
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = null
                        )
                        Text(
                            label,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun QuickRecordDialog(
    config: QuickRecordConfig,
    allAvailable: List<Pair<String, String>>,
    onToggleEnabled: (Boolean) -> Unit,
    onSaveSelected: (List<String>) -> Unit,
    onResetRecommended: () -> Unit,
    onDismiss: () -> Unit,
    excludedAutoIds: Set<String> = emptySet()
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("快捷记录") },
        text = {
            QuickRecordConfigContent(
                config = config,
                allAvailable = allAvailable,
                onToggleEnabled = onToggleEnabled,
                onSaveSelected = onSaveSelected,
                onResetRecommended = onResetRecommended,
                excludedAutoIds = excludedAutoIds
            )
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("完成") }
        }
    )
}
