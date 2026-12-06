package io.github.doubaoa11y

import android.content.Context
import android.content.Intent
import android.os.Build

object XinzhiBroadcast {
    const val PACKAGE = "com.aaa.xzhd.xzreader.voiceback"
    const val CLOSED = -1
    const val FULL = 0

    fun region(eligible: Boolean, upperExpanded: Boolean, keyboardTop: Int?): Int = when {
        !eligible -> CLOSED
        upperExpanded -> FULL
        else -> keyboardTop?.takeIf { it > 0 } ?: CLOSED
    }

    fun send(context: Context, region: Int) {
        require(Build.VERSION.SDK_INT >= 31 && region >= CLOSED)
        val action = if (region == CLOSED) "android.intent.action.voiceback_close_input_method"
            else "android.intent.action.voiceback_open_input_method"
        val intent = Intent(action).setPackage(PACKAGE).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        if (region > 0) intent.putExtra("height", region)
        context.sendBroadcast(intent)
    }
}
