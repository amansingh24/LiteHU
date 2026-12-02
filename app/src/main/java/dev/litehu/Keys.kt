package dev.litehu

import android.view.KeyEvent

/** Maps head unit / steering wheel keys to Android Auto key codes. 0 = not handled. */
object Keys {
    fun toAa(code: Int): Int = when (code) {
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> 85
        KeyEvent.KEYCODE_MEDIA_PLAY -> 126
        KeyEvent.KEYCODE_MEDIA_PAUSE -> 127
        KeyEvent.KEYCODE_MEDIA_STOP -> 86
        KeyEvent.KEYCODE_MEDIA_NEXT -> 87
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> 88
        KeyEvent.KEYCODE_CALL -> 5
        KeyEvent.KEYCODE_ENDCALL -> 6
        KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_ASSIST -> 231
        KeyEvent.KEYCODE_DPAD_UP -> 19
        KeyEvent.KEYCODE_DPAD_DOWN -> 20
        KeyEvent.KEYCODE_DPAD_LEFT -> 21
        KeyEvent.KEYCODE_DPAD_RIGHT -> 22
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> 23
        KeyEvent.KEYCODE_BACK -> 4
        else -> 0
    }
}
