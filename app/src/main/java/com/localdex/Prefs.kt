package com.localdex

import android.content.Context

object Prefs {
    private const val PREFS_NAME = "localdex_prefs"
    private const val KEY_HAS_PAIRED = "has_paired_before"
    private const val KEY_DISPLAY_SPEC = "display_spec"
    private const val KEY_AUTO_FIT_DISPLAY = "auto_fit_display"
    private const val KEY_FREEFORM_RESTORE_PENDING = "freeform_restore_pending"
    private const val KEY_PREVIOUS_FREEFORM_SUPPORT = "previous_freeform_support"

    const val DEFAULT_DISPLAY_SPEC = "1920x1440/240"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun hasPairedBefore(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HAS_PAIRED, false)

    fun setHasPairedBefore(context: Context) {
        prefs(context).edit().putBoolean(KEY_HAS_PAIRED, true).apply()
    }

    fun getDisplaySpec(context: Context): String =
        prefs(context).getString(KEY_DISPLAY_SPEC, DEFAULT_DISPLAY_SPEC) ?: DEFAULT_DISPLAY_SPEC

    fun setDisplaySpec(context: Context, spec: String) {
        prefs(context).edit().putString(KEY_DISPLAY_SPEC, spec).apply()
    }

    fun isAutoFitDisplay(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_FIT_DISPLAY, true)

    fun setAutoFitDisplay(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_FIT_DISPLAY, enabled).apply()
    }

    fun setPendingFreeformRestore(context: Context, previousValue: String) {
        prefs(context).edit()
            .putBoolean(KEY_FREEFORM_RESTORE_PENDING, true)
            .putString(KEY_PREVIOUS_FREEFORM_SUPPORT, previousValue)
            .commit()
    }

    fun getPendingFreeformRestore(context: Context): String? {
        val prefs = prefs(context)
        if (!prefs.getBoolean(KEY_FREEFORM_RESTORE_PENDING, false)) return null
        return prefs.getString(KEY_PREVIOUS_FREEFORM_SUPPORT, "null") ?: "null"
    }

    fun clearPendingFreeformRestore(context: Context) {
        prefs(context).edit()
            .remove(KEY_FREEFORM_RESTORE_PENDING)
            .remove(KEY_PREVIOUS_FREEFORM_SUPPORT)
            .commit()
    }
}
