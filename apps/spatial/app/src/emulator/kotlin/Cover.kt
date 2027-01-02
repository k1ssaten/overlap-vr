package io.github.haor.overlap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The system of the emulator never covers a Stage. This plays it: `adb shell am broadcast -n
 * <application>/io.github.haor.overlap.Cover`. With `--ei times 9` each next room is
 * covered as soon as it is there. With `--ei back 300` the user goes back that many ms after the
 * last one was covered; the system of the emulator drops the real key while a room opens.
 */
class Cover : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val times = intent.getIntExtra("times", 1)
        val back = intent.getIntExtra("back", -1)
        MainScope().launch {
            for (i in 1..times) {
                val door = Visit.door
                Visit.covered(door, 0)
                if (i < times)
                    withTimeoutOrNull(20_000) { while (Visit.door == door) delay(20) }
                        ?: return@launch
            }
            if (back < 0) return@launch
            delay(back.toLong())
            Hub.note("back is played after $back ms in room ${Visit.door}")
            RoomDoor.at(Visit.door)?.onBackPressedDispatcher?.onBackPressed()
        }
    }
}
