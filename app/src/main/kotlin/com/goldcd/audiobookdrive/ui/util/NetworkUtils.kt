package com.goldcd.audiobookdrive.ui.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

object NetworkUtils {
    /**
     * Returns true when the active internet connection is traversing cellular mobile data
     * (without Wi-Fi or Ethernet transport).
     */
    fun isOnMobileData(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        val hasUnmeteredLocalTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !hasUnmeteredLocalTransport
    }
}
