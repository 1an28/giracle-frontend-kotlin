package com.giracle.android

import android.widget.Magnifier
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * 文字を選ぶときの拡大鏡を出さない。Robolectric では拡大鏡の面 (Surface) が作られず、閉じるときに
 * `Magnifier$InternalPopupWindow.destroy` の NullPointerException で落ちるため (4.18.1 で起きた。D-163)
 */
@Implements(Magnifier::class)
class NoMagnifier {
    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float) = Unit
    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float, magnifierCenterX: Float, magnifierCenterY: Float) = Unit
    @Implementation fun update() = Unit
    @Implementation fun dismiss() = Unit
}
