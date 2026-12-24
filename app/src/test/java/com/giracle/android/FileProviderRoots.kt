package com.giracle.android

import androidx.core.content.FileProvider

/**
 * FileProvider は置き場所を static に覚える。Robolectric はテストごとにキャッシュの場所を変えるので、FileProvider を使うテストは
 * 前と後で忘れさせる (後で忘れさせないと、同じプロセスの次のテストが前の場所を使って落ちる)
 */
internal fun forgetFileProviderRoots() {
    val cache = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null) as MutableMap<*, *>
    synchronized(cache) { cache.clear() }
}
