package com.spatialvr.launcher

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class AppCatalogManager(private val context: Context) {

    private var cachedJson: String? = null

    fun isMonadoInstalled(): Boolean {
        val pm = context.packageManager
        val candidates = listOf(
            "org.freedesktop.monado.openxr_runtime",
            "org.freedesktop.monado.openxr_runtime.out_of_process",
            "org.freedesktop.monado.openxr_runtime.in_process"
        )
        for (pkg in candidates) {
            try {
                pm.getPackageInfo(pkg, 0)
                return true
            } catch (_: Exception) {}
        }
        return false
    }

    fun getInstalledAppsJson(forceRefresh: Boolean = false): String {
        if (!forceRefresh && cachedJson != null) return cachedJson!!

        val pm = context.packageManager
        val questPackages = mutableSetOf<String>()
        val excludeFromVr = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.sec.android.app.sbrowser",
            "org.mozilla.firefox",
            "org.godotengine.editor.v4"
        )

        val xrCategories = listOf(
            "org.khronos.openxr.intent.category.IMMERSIVE_HMD",
            "com.oculus.intent.category.VR"
        )
        for (cat in xrCategories) {
            try {
                val xrIntent = Intent(Intent.ACTION_MAIN).addCategory(cat)
                val list = pm.queryIntentActivities(xrIntent, PackageManager.MATCH_ALL)
                for (ri in list) {
                    val p = ri.activityInfo.packageName
                    if (!excludeFromVr.contains(p)) questPackages.add(p)
                }
            } catch (_: Exception) {}
        }

        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val activities = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val seen = mutableSetOf<String>()
        val items = mutableListOf<JSONObject>()

        for (ri in activities) {
            val pkg = ri.activityInfo.packageName
            if (pkg == context.packageName || !seen.add(pkg)) continue
            val label = ri.loadLabel(pm)?.toString() ?: pkg
            val isQuestVr = !excludeFromVr.contains(pkg) && (
                questPackages.contains(pkg) ||
                    label.contains(" VR", ignoreCase = true) ||
                    label.endsWith("VR", ignoreCase = true) ||
                    pkg.contains("oculus", ignoreCase = true)
                )

            val iconB64 = try {
                drawableToBase64(ri.loadIcon(pm))
            } catch (_: Exception) {
                ""
            }

            items.add(JSONObject().apply {
                put("pkg", pkg)
                put("name", label)
                put("isVr", isQuestVr)
                put("runtime", if (isQuestVr) "OpenXR · Meta Quest" else "Android 2D")
                put("icon", iconB64)
            })
        }

        items.sortWith(compareByDescending<JSONObject> { it.optBoolean("isVr") }
            .thenBy { it.optString("name").lowercase() })

        val arr = JSONArray()
        for (obj in items.take(90)) arr.put(obj)
        cachedJson = arr.toString()
        return cachedJson!!
    }

    fun launchApp(packageName: String): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun drawableToBase64(drawable: Drawable): String {
        val size = 72
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 88, baos)
        bmp.recycle()
        return "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }
}
