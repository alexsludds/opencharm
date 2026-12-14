package dev.opencharm.intents

import dev.opencharm.intents.LocalIntent.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LocalIntentsTest {
    private fun p(s: String) = LocalIntents.parse(s)

    @Test fun timers() {
        assertEquals(Timer(300), p("Set a timer for 5 minutes"))
        assertEquals(Timer(300), p("five minute timer"))
        assertEquals(Timer(5400), p("timer for an hour and a half"))
        assertEquals(Timer(1800), p("set a timer for half an hour"))
        assertEquals(Timer(90), p("timer 90 seconds"))
        assertEquals(Timer(7800), p("set a timer for 2 hours 10 minutes"))
        assertEquals(Timer(600, "pasta"), p("set a 10 minute timer for pasta"))
        assertEquals(CancelTimer, p("cancel the timer"))
        assertEquals(CancelTimer, p("stop the alarm"))
    }

    @Test fun walking() {
        assertEquals(Walk("Ferry Building"), p("Walk me to the Ferry Building"))
        assertEquals(Walk("500 Valencia St"), p("directions to 500 Valencia St."))
        assertEquals(Walk("coffee shop"), p("take me to the nearest coffee shop"))
        assertEquals(Walk("Dolores Park"), p("how do I get to Dolores Park?"))
        assertEquals(StopWalk, p("stop directions"))
        assertEquals(StopWalk, p("end navigation"))
        assertEquals(CancelTimer, p("stop the timer"))
    }

    @Test fun lights() {
        assertEquals(Lights(false, null), p("turn off the lights"))
        assertEquals(Lights(true, "living room"), p("turn on the living room lights"))
        assertEquals(Lights(false, "bedroom"), p("bedroom lamp off"))
        assertEquals(Lights(true, "kitchen"), p("Switch the kitchen light on."))
    }

    @Test fun media() {
        assertEquals(Media("pause"), p("pause"))
        assertEquals(Media("play"), p("resume"))
        assertEquals(Media("next"), p("skip this"))
        assertEquals(Media("back", 30), p("go back"))
        assertEquals(Media("back", 60), p("rewind 1 minute"))
        assertEquals(Media("forward", 30), p("skip forward 30 seconds"))
    }

    @Test fun misc() {
        assertEquals(Time, p("what time is it"))
        assertEquals(Battery, p("how's my battery"))
        assertEquals(ReadMessages, p("read my messages"))
        assertEquals(ReadMessages, p("any new texts?"))
        assertNull(p("write an email to my landlord about the heating"))
        assertEquals("1 hour 30 minutes", LocalIntents.say(5400))
    }

    @Test fun listening() {
        assertEquals(LocalIntent.Listen("podcast"), p("play my latest podcast"))
        assertEquals(LocalIntent.Listen("podcast"), p("Put on the newest episode."))
        assertEquals(LocalIntent.Listen("book"), p("resume my book"))
        assertEquals(LocalIntent.Listen("book"), p("continue my audiobook"))
        assertEquals(LocalIntent.Listen("last"), p("pick up where I left off"))
        assertEquals(LocalIntent.Speed(1.5f), p("play at 1.5x"))
        assertEquals(LocalIntent.Speed(1f), p("speed normal"))
        assertEquals(LocalIntent.Sleep(1200), p("set a sleep timer for 20 minutes"))
        assertEquals(LocalIntent.Sleep(0), p("sleep at the end of this episode"))
        assertEquals(LocalIntent.Sleep(-1), p("cancel the sleep timer"))
        assertEquals(Timer(300), p("set a timer for 5 minutes"))
        assertEquals(Media("play"), p("resume"))
    }
}
