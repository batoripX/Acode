package com.silkimen.http

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

object JsonUtils {
    @JvmStatic
    @Throws(JSONException::class)
    fun getStringMap(`object`: JSONObject?): HashMap<String, String> {
        val map = HashMap<String, String>()
        if (`object` == null) return map

        for (key in `object`.keys()) {
            map[key] = `object`.getString(key)
        }
        return map
    }

    @JvmStatic
    @Throws(JSONException::class)
    fun getObjectMap(`object`: JSONObject?): HashMap<String, Any> {
        val map = HashMap<String, Any>()
        if (`object` == null) return map

        for (key in `object`.keys()) {
            val value = `object`.get(key)
            map[key] = if (value is JSONArray) {
                getObjectList(value)
            } else {
                value
            }
        }
        return map
    }

    @JvmStatic
    @Throws(JSONException::class)
    fun getObjectList(array: JSONArray): ArrayList<Any> {
        val list = ArrayList<Any>(array.length())
        for (i in 0 until array.length()) {
            list.add(array.get(i))
        }
        return list
    }
}

