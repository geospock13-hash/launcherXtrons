package com.artefgo.metro.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface

/** Atajos para llegar a las opciones de desarrollador y ver datos útiles para conectar por ADB. */
object DevTools {
    fun isEnabled(ctx: Context): Boolean =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    fun isAdbEnabled(ctx: Context): Boolean =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1

    private fun start(ctx: Context, intent: Intent): Boolean =
        runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess

    fun openAbout(ctx: Context) {
        val ok = start(ctx, Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
            || start(ctx, Intent(Settings.ACTION_SETTINGS))
        if (ok) Toast.makeText(ctx, "Toca 7 veces \"Número de compilación\"", Toast.LENGTH_LONG).show()
    }

    fun openDeveloper(ctx: Context) {
        if (!isEnabled(ctx)) {
            Toast.makeText(ctx, "Primero actívalas: toca 7 veces \"Número de compilación\"", Toast.LENGTH_LONG).show()
            openAbout(ctx)
            return
        }
        val ok = start(ctx, Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            || start(ctx, Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.DevelopmentSettings")))
            || start(ctx, Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.Settings\$DevelopmentSettingsDashboardActivity")))
        if (!ok) {
            Toast.makeText(ctx, "La radio no deja abrirlas directo; búscalas en Ajustes → Sistema", Toast.LENGTH_LONG).show()
            start(ctx, Intent(Settings.ACTION_SETTINGS))
        }
    }

    fun openSystemInfo(ctx: Context) {
        start(ctx, Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) || start(ctx, Intent(Settings.ACTION_SETTINGS))
    }

    /** Modelo, Android e IP local (la IP sirve para conectar por ADB inalámbrico). */
    fun summary(ctx: Context): String {
        val ip = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }.getOrNull() ?: "sin red"
        return "Equipo: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · IP: $ip"
    }
}
