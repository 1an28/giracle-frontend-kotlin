package com.giracle.android

import com.giracle.android.ui.channel.actionPreview
import org.junit.Assert.assertEquals
import org.junit.Test

/** 長押しのメニューの先頭に出す、選んだメッセージの中身 (#75、D-131) */
class ActionPreviewTest {
    @Test fun bodyIsJoinedIntoOneLine() = assertEquals("一行目 二行目", actionPreview("  一行目\n\n二行目 ", emptyList()))
    @Test fun attachmentNamesWhenNoBody() = assertEquals("a.png、b.pdf", actionPreview(" \n", listOf("a.png", "", "b.pdf")))
    @Test fun emptyWhenNothing() = assertEquals("", actionPreview("", emptyList()))
}
