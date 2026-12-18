package com.sonarpresence.recorder

import com.sonarpresence.dsp.PresenceDetector

/** What the main screen shows, in plain words. */
enum class RoomState(val key: String, val title: Int, val sub: Int, val bg: Int, val fg: Int) {
    IDLE("idle", R.string.st_idle, R.string.st_idle_sub, R.color.st_idle_bg, R.color.st_idle_fg),
    STARTING("starting", R.string.st_starting, R.string.st_starting_sub, R.color.st_wait_bg, R.color.st_wait_fg),
    COUNTDOWN("countdown", R.string.st_countdown, R.string.st_countdown_sub, R.color.st_wait_bg, R.color.st_wait_fg),
    EMPTY("empty", R.string.st_empty, R.string.st_empty_sub, R.color.st_empty_bg, R.color.st_empty_fg),
    STILL("still", R.string.st_still, R.string.st_still_sub, R.color.st_still_bg, R.color.st_still_fg),
    MOVING("moving", R.string.st_moving, R.string.st_moving_sub, R.color.st_moving_bg, R.color.st_moving_fg),
    NO_MODEL("no_model", R.string.st_no_model, R.string.st_no_model_sub, R.color.st_idle_bg, R.color.st_idle_fg);

    companion object {
        /** Current state from the controller. */
        fun now(): RoomState {
            val c = SonarController
            return when (c.mode) {
                SonarController.Mode.IDLE, SonarController.Mode.DEVICE_CHECK -> IDLE
                SonarController.Mode.COUNTDOWN -> COUNTDOWN
                SonarController.Mode.LIVE, SonarController.Mode.RECORDING -> {
                    val d = c.lastDetection
                    when {
                        d != null -> from(d, c.classNames)
                        c.detectionOff -> NO_MODEL
                        else -> STARTING
                    }
                }
            }
        }

        fun from(r: PresenceDetector.Result, classes: List<String>): RoomState {
            if (!r.personPresent) return EMPTY
            val still = classes.indexOf("still").takeIf { it >= 0 }?.let { r.smoothed[it] } ?: 0.0
            val moving = classes.indexOf("moving").takeIf { it >= 0 }?.let { r.smoothed[it] } ?: 0.0
            return if (moving > still) MOVING else STILL
        }

        /** How sure the model is about what it shows, 0..1. */
        fun confidence(r: PresenceDetector.Result): Double =
            if (r.personPresent) r.presenceProbability else 1.0 - r.presenceProbability
    }
}
