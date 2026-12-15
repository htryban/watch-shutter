package com.trydent.watchshutter

import android.content.Context

/** Last-used settings, shared by the tile and the app. */
object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("shutter", Context.MODE_PRIVATE)
    fun front(c: Context) = sp(c).getBoolean("front", false)
    fun setFront(c: Context, v: Boolean) = sp(c).edit().putBoolean("front", v).apply()
    fun video(c: Context) = sp(c).getBoolean("video", false)
    fun setVideo(c: Context, v: Boolean) = sp(c).edit().putBoolean("video", v).apply()
    fun delay(c: Context) = sp(c).getInt("delay", 5)
    fun setDelay(c: Context, v: Int) = sp(c).edit().putInt("delay", v).apply()
    /** Show the phone camera on the watch during the countdown (and the photo afterwards). */
    fun preview(c: Context) = sp(c).getBoolean("preview", true)
    fun setPreview(c: Context, v: Boolean) = sp(c).edit().putBoolean("preview", v).apply()
    /** Viewfinder zoom: 0 fill the round screen, 1 medium, 2 whole phone screen, 3 inside the circle. */
    fun zoom(c: Context) = sp(c).getInt("zoom", 1)
    fun setZoom(c: Context, v: Int) = sp(c).edit().putInt("zoom", v).apply()
}
