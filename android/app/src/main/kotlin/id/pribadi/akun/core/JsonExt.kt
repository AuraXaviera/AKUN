package id.pribadi.akun.core

import org.json.JSONObject

/** Text value of [name], or "" when it is missing or JSON null (`optString` returns "null"). */
fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name, "")
