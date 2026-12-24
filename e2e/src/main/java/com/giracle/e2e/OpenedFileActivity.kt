package com.giracle.e2e

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** 「ほかのアプリ」の代わり (D-181)。アプリが開いた添付を読み、大きさと種類を画面に出す */
class OpenedFileActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val got = runCatching { contentResolver.openInputStream(intent.data!!)!!.use { it.readBytes().size.toString() } }
            .getOrElse { "${it.javaClass.simpleName}: ${it.message}" }
        setContentView(TextView(this).apply { text = "$PREFIX size=$got type=${intent.type}" })
    }

    companion object {
        const val PREFIX = "e2e-opened"
        const val TYPE = "application/x-7z-compressed"
    }
}
