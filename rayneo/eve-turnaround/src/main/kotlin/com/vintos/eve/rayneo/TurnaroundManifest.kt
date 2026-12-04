package com.vintos.eve.rayneo

import org.json.JSONObject

/** Reads assets/turnaround/turnaround.json written by rayneo/tools/prep_turnaround.py. */
object TurnaroundManifest {
    fun parse(json: String): List<TurnView> {
        val rows = JSONObject(json).getJSONArray("views")
        require(rows.length() >= 2)
        val views = List(rows.length()) { i ->
            val r = rows.getJSONObject(i)
            val v = TurnView(
                file = r.getString("file"),
                angle = r.getDouble("angle").toFloat(),
                frameWidth = r.getInt("frameWidth"),
                frameHeight = r.getInt("frameHeight"),
                headTop = r.getInt("headTop"),
                footBottom = r.getInt("footBottom"),
                footCenterX = r.getDouble("footCenterX").toFloat(),
            )
            require(!v.file.contains('/') && v.file.endsWith(".png"))
            require(v.frameWidth > 0 && v.headTop >= 0 && v.footBottom in (v.headTop + 1) until v.frameHeight + 1)
            require(v.footCenterX in 0f..v.frameWidth.toFloat() && v.angle in 0f..359.99f)
            v
        }.sortedBy { it.angle }
        require(views.zipWithNext().all { (x, y) -> y.angle > x.angle })
        return views
    }
}
