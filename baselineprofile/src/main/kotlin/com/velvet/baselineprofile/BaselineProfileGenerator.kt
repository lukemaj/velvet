package com.velvet.baselineprofile

import android.view.KeyEvent
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Records what Velvet runs on a cold start and on the journey a viewer takes
 * most: down the Home rows, into a title, into the player, back, and a search.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generate() = rule.collect(packageName = "com.velvet.tv", includeInStartupProfile = true) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        fun press(code: Int, times: Int = 1, pauseMs: Long = 250) = repeat(times) {
            device.pressKeyCode(code)
            Thread.sleep(pauseMs)
        }

        pressHome()
        // Demo mode: the same screens on synthetic data, with no account on the device.
        startActivityAndWait { it.putExtra("velvet.demo", true) }
        Thread.sleep(1_000)

        // Open Lists from Home and verify a synthetic list before returning to the hero.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_DOWN, 4)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        check(device.wait(Until.hasObject(By.text("Weekend Picks")), 5_000)) { "Demo list missing" }
        press(KeyEvent.KEYCODE_BACK, 2, pauseMs = 500)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)

        // Home: hero carousel, then down and along the rows.
        press(KeyEvent.KEYCODE_DPAD_RIGHT, 3)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_RIGHT, 4)
        press(KeyEvent.KEYCODE_DPAD_DOWN, 3)
        press(KeyEvent.KEYCODE_DPAD_RIGHT, 6)
        press(KeyEvent.KEYCODE_DPAD_UP, 3)

        // Details: source sheet, season menu, episodes, cast.
        press(KeyEvent.KEYCODE_DPAD_CENTER, pauseMs = 800)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_CENTER, pauseMs = 500)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER, pauseMs = 500)
        press(KeyEvent.KEYCODE_DPAD_RIGHT, 2)
        // Down to More Like This and on to the cast, then back up to walk More Like This.
        press(KeyEvent.KEYCODE_DPAD_DOWN, 2)
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_RIGHT, 3)

        // Player: HUD, a menu, seek.
        press(KeyEvent.KEYCODE_DPAD_CENTER, pauseMs = 1_200)
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_CENTER, pauseMs = 500)
        press(KeyEvent.KEYCODE_BACK, pauseMs = 500)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_RIGHT, 3)
        press(KeyEvent.KEYCODE_BACK, 2, pauseMs = 700)

        // Search through the side rail: Back to the row's start, Back opens the rail, Up to Search.
        // Then open the TV keyboard on the query field, type, put the keyboard away, walk the results.
        press(KeyEvent.KEYCODE_BACK, 2, pauseMs = 500)
        press(KeyEvent.KEYCODE_DPAD_UP, pauseMs = 400)
        press(KeyEvent.KEYCODE_DPAD_CENTER, pauseMs = 800)
        press(KeyEvent.KEYCODE_DPAD_CENTER, pauseMs = 1_000)
        device.executeShellCommand("input text lo")
        Thread.sleep(1_000)
        press(KeyEvent.KEYCODE_BACK, pauseMs = 500)
        press(KeyEvent.KEYCODE_DPAD_DOWN, 2)
        press(KeyEvent.KEYCODE_DPAD_RIGHT, 3)
        press(KeyEvent.KEYCODE_BACK, pauseMs = 500)

        // Library: Back opens the rail (focus is at the row's start), Down to Library, then down a grid column.
        press(KeyEvent.KEYCODE_BACK, pauseMs = 400)
        press(KeyEvent.KEYCODE_DPAD_DOWN, 4, pauseMs = 300)
        press(KeyEvent.KEYCODE_DPAD_CENTER, pauseMs = 1_000)
        press(KeyEvent.KEYCODE_DPAD_RIGHT, 3)
        press(KeyEvent.KEYCODE_DPAD_DOWN, 4)
        press(KeyEvent.KEYCODE_DPAD_UP, 4)
    }
}
