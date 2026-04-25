package com.yourapp.linux

import android.system.virtualmachine.VirtualMachine
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View

class InputForwarder(
    private val vm: VirtualMachine,
    private val vmWidth: Int,
    private val vmHeight: Int
) : View.OnTouchListener, View.OnKeyListener {

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        val scaleX = vmWidth.toFloat() / v.width.coerceAtLeast(1)
        val scaleY = vmHeight.toFloat() / v.height.coerceAtLeast(1)

        val action = event.actionMasked
        val index = event.actionIndex

        when (action) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_UP,
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_CANCEL -> {
                val count = if (action == MotionEvent.ACTION_MOVE) event.pointerCount else 1
                val startIdx = if (action == MotionEvent.ACTION_MOVE) 0 else index

                for (i in startIdx until startIdx + count) {
                    val pId = event.getPointerId(i)
                    val x = (event.getX(i) * scaleX).toInt().coerceIn(0, vmWidth - 1)
                    val y = (event.getY(i) * scaleY).toInt().coerceIn(0, vmHeight - 1)
                    val pressure = (event.getPressure(i) * 255).toInt().coerceIn(0, 255)
                    val major = (event.getTouchMajor(i) * scaleX).toInt().coerceAtLeast(1)
                    vm.sendMultiTouchEvent(action, pId, x, y, MotionEvent.TOOL_TYPE_FINGER, pressure, major, major)
                }
            }
        }
        return true
    }

    override fun onKey(v: View, keyCode: Int, event: KeyEvent): Boolean {
        val scanCode = androidToEvdev(keyCode)?.toShort() ?: return false
        vm.sendKeyEvent(scanCode, event.action == KeyEvent.ACTION_DOWN)
        return true
    }

    // Android keycode → Linux evdev scan code (from linux/input-event-codes.h)
    private fun androidToEvdev(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_ENTER       -> 28   // KEY_ENTER
        KeyEvent.KEYCODE_ESCAPE      -> 1    // KEY_ESC
        KeyEvent.KEYCODE_DEL         -> 14   // KEY_BACKSPACE
        KeyEvent.KEYCODE_FORWARD_DEL -> 111  // KEY_DELETE
        KeyEvent.KEYCODE_TAB         -> 15   // KEY_TAB
        KeyEvent.KEYCODE_SPACE       -> 57   // KEY_SPACE
        KeyEvent.KEYCODE_DPAD_UP     -> 103  // KEY_UP
        KeyEvent.KEYCODE_DPAD_DOWN   -> 108  // KEY_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT   -> 105  // KEY_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT  -> 106  // KEY_RIGHT
        KeyEvent.KEYCODE_HOME        -> 102  // KEY_HOME
        KeyEvent.KEYCODE_MOVE_END    -> 107  // KEY_END
        KeyEvent.KEYCODE_PAGE_UP     -> 104  // KEY_PAGEUP
        KeyEvent.KEYCODE_PAGE_DOWN   -> 109  // KEY_PAGEDOWN
        KeyEvent.KEYCODE_SHIFT_LEFT  -> 42   // KEY_LEFTSHIFT
        KeyEvent.KEYCODE_SHIFT_RIGHT -> 54   // KEY_RIGHTSHIFT
        KeyEvent.KEYCODE_CTRL_LEFT   -> 29   // KEY_LEFTCTRL
        KeyEvent.KEYCODE_CTRL_RIGHT  -> 97   // KEY_RIGHTCTRL
        KeyEvent.KEYCODE_ALT_LEFT    -> 56   // KEY_LEFTALT
        KeyEvent.KEYCODE_ALT_RIGHT   -> 100  // KEY_RIGHTALT
        KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> 125 // KEY_LEFTMETA
        KeyEvent.KEYCODE_A -> 30; KeyEvent.KEYCODE_B -> 48; KeyEvent.KEYCODE_C -> 46
        KeyEvent.KEYCODE_D -> 32; KeyEvent.KEYCODE_E -> 18; KeyEvent.KEYCODE_F -> 33
        KeyEvent.KEYCODE_G -> 34; KeyEvent.KEYCODE_H -> 35; KeyEvent.KEYCODE_I -> 23
        KeyEvent.KEYCODE_J -> 36; KeyEvent.KEYCODE_K -> 37; KeyEvent.KEYCODE_L -> 38
        KeyEvent.KEYCODE_M -> 50; KeyEvent.KEYCODE_N -> 49; KeyEvent.KEYCODE_O -> 24
        KeyEvent.KEYCODE_P -> 25; KeyEvent.KEYCODE_Q -> 16; KeyEvent.KEYCODE_R -> 19
        KeyEvent.KEYCODE_S -> 31; KeyEvent.KEYCODE_T -> 20; KeyEvent.KEYCODE_U -> 22
        KeyEvent.KEYCODE_V -> 47; KeyEvent.KEYCODE_W -> 17; KeyEvent.KEYCODE_X -> 45
        KeyEvent.KEYCODE_Y -> 21; KeyEvent.KEYCODE_Z -> 44
        KeyEvent.KEYCODE_0 -> 11; KeyEvent.KEYCODE_1 -> 2;  KeyEvent.KEYCODE_2 -> 3
        KeyEvent.KEYCODE_3 -> 4;  KeyEvent.KEYCODE_4 -> 5;  KeyEvent.KEYCODE_5 -> 6
        KeyEvent.KEYCODE_6 -> 7;  KeyEvent.KEYCODE_7 -> 8;  KeyEvent.KEYCODE_8 -> 9
        KeyEvent.KEYCODE_9 -> 10
        KeyEvent.KEYCODE_MINUS       -> 12   // KEY_MINUS
        KeyEvent.KEYCODE_EQUALS      -> 13   // KEY_EQUAL
        KeyEvent.KEYCODE_LEFT_BRACKET  -> 26 // KEY_LEFTBRACE
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 27 // KEY_RIGHTBRACE
        KeyEvent.KEYCODE_BACKSLASH   -> 43   // KEY_BACKSLASH
        KeyEvent.KEYCODE_SEMICOLON   -> 39   // KEY_SEMICOLON
        KeyEvent.KEYCODE_APOSTROPHE  -> 40   // KEY_APOSTROPHE
        KeyEvent.KEYCODE_GRAVE       -> 41   // KEY_GRAVE
        KeyEvent.KEYCODE_COMMA       -> 51   // KEY_COMMA
        KeyEvent.KEYCODE_PERIOD      -> 52   // KEY_DOT
        KeyEvent.KEYCODE_SLASH       -> 53   // KEY_SLASH
        else -> null
    }
}
