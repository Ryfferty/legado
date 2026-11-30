package io.legado.app.data.entities

import com.google.gson.JsonArray
import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive
import com.google.gson.JsonSerializationContext
import com.google.gson.JsonSerializer
import java.lang.reflect.Type

/**
 * [BookSource.requiredPacks] 的宽松 JSON 适配器。
 *
 * 书源 JSON 里的 requiredPacks 是可选字段，写错也不能让整个书源导入失败：
 * * 数组中的字符串原样保留；数字/布尔等标量转成文本，导入提示会标为无效 id；
 * * 对象/数组元素直接忽略；
 * * 顶层不是数组时视为未声明（null）。
 *
 * 序列化仍输出字符串数组，未声明（null）时由 Gson 默认跳过，存量书源导出不变。
 */
class RequiredPacksJsonAdapter : JsonSerializer<List<String>?>,
    JsonDeserializer<List<String>?> {

    override fun serialize(
        src: List<String>?,
        typeOfSrc: Type,
        context: JsonSerializationContext,
    ): JsonElement = JsonArray().apply {
        src.orEmpty().forEach { add(JsonPrimitive(it)) }
    }

    override fun deserialize(
        json: JsonElement,
        typeOfT: Type,
        context: JsonDeserializationContext,
    ): List<String>? {
        if (!json.isJsonArray) return null
        return json.asJsonArray.mapNotNull { element ->
            if (element.isJsonPrimitive) element.asString else null
        }.takeIf { it.isNotEmpty() }
    }
}