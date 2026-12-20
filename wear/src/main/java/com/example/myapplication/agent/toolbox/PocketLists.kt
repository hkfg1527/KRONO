package com.example.myapplication.agent.toolbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.util.UUID

/** Private watch data. The plan and personal ledger have separate bounded stores. */
internal object PocketLists {
    private const val LIMIT = 100
    val lists = listOf("todo", "shopping", "notes", "expenses")

    @Synchronized
    fun execute(context: Context, plan: Boolean, args: JSONObject): JSONObject {
        val key = if (plan) "plan" else "personal"
        val store = context.getSharedPreferences("wrist_lists", Context.MODE_PRIVATE)
        val items = JSONArray(store.getString(key, "[]") ?: "[]")
        val list = if (plan) "plan" else args.optString("list", "")
        require(plan || list.isEmpty() || list in lists) { "未知清单" }
        val action = args.getString("action")
        val result = JSONObject().put("status", "success")
        if (action == "list") {
            val query = args.optString("query").take(120)
            val offset = args.optInt("offset", 0)
            require(offset >= 0)
            val page = JSONArray()
            var count = 0
            var total = BigDecimal("0.00")
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                if (list.isNotEmpty() && list != item.getString("list")) continue
                if (!item.getString("text").contains(query, ignoreCase = true)) continue
                if (count++ >= offset && page.length() < 10) page.put(item)
                if (item.has("amount")) total += item.getString("amount").toBigDecimal()
            }
            if (list == "expenses") result.put("total", total.toPlainString())
            return result.put("items", page).put("count", count).put("offset", offset)
        }
        val item = if (action == "add") {
            require(items.length() < LIMIT) { "已满 100 条，请先整理旧记录" }
            val text = (args.opt("text") as? String).orEmpty().trim()
            require(text.length in 1..240) { "内容须为 1 至 240 字" }
            val entry = JSONObject().put("id", UUID.randomUUID().toString())
                .put("list", list.ifEmpty { "todo" }).put("text", text)
                .put("created_ms", System.currentTimeMillis()).put("done", false)
            if (list == "expenses") {
                val value = args.optString("amount")
                require(value.matches(Regex("[0-9]{1,8}([.][0-9]{1,2})?")) &&
                    value.toBigDecimal().signum() > 0) { "请输入正数金额，最多两位小数" }
                entry.put("amount", value.toBigDecimal().setScale(2).toPlainString())
            }
            items.put(entry)
            entry
        } else {
            val id = args.getString("id")
            val index = (0 until items.length()).firstOrNull { items.getJSONObject(it).getString("id") == id }
                ?: error("找不到指定条目")
            val entry = items.getJSONObject(index)
            require(list.isEmpty() || entry.getString("list") == list) { "条目不属于指定清单" }
            when (action) {
                "complete", "reopen" -> entry.put("done", action == "complete")
                "remove" -> items.remove(index)
                else -> error("未知清单操作")
            }
            entry
        }
        check(store.edit().putString(key, items.toString()).commit()) { "无法保存清单" }
        return result.put("id", item.getString("id")).put("done", item.getBoolean("done")).put("action", action)
    }
}
