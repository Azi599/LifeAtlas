package com.lifeatlas.app

import org.json.JSONObject

class ExternalActions(private val store: AtlasStore) {
    companion object {
        val ids = setOf("system.undo", "system.redo")
    }

    fun dispatch(action: String, args: JSONObject): JSONObject = when (action) {
        "system.undo" -> {
            val (title, ids) = store.undoWithTouchedIds(false)
            obj("message" to "已撤销：$title", "touchedRecordIds" to org.json.JSONArray(ids.toList()))
        }
        "system.redo" -> {
            val (title, ids) = store.undoWithTouchedIds(true)
            obj("message" to "已恢复：$title", "touchedRecordIds" to org.json.JSONArray(ids.toList()))
        }
        else -> error("未注册的外部操作")
    }
}
