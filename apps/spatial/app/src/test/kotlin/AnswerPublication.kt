package io.github.haor.overlap

import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.Sightings
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** A link callback sees the live fit. Other threads still see the last complete operation. */
internal fun answerPublication() {
    val places = listOf(Station("a", 2, Move.NONE, 8), Station("b", 2, Move.NONE, 9))
    val fit = Found("home", places, list = places, at = 5.0)
    val empty = answerView
    // Whether to measure again is a decision. It waits until a return in progress has ended.
    val decisions = mutableListOf<CompletableFuture<Boolean>>()
    fun linkRead() {
        check(Hub.found === fit && Hub.locked == 2 && Hub.usableFit === fit)
        check(Hub.windowPlaces == places && Hub.saved == true)
    }
    withAnswer {
        fits.keepPlaces(places, 4.0)
        check(Hub.found == null && Hub.locked == 2)
        changeAnswer { fits.install(fit, null, 2, measured = true, samePictures = true) }
        linkRead()
        answers.archive.systemChanged()
        check(Hub.systemUpdated)
        answers.archive.savingOffline()
        check(Hub.saved == null && !Hub.systemUpdated)
        answers.archive.keepRoom(null)
        val sight = Sightings(Rig.design(ImageSize.PICO))
        answers.capture.leave("home", sight, true) { 2.0 }
        check(Hub.resumeUntil == 182.0 && Hub.resumeGuide)
        answers.capture.discardInterrupted()
        answers.archive.keepSweep("home", sight, null, null)
        check(!Hub.waitingForList)
        answers.archive.lostPlacement()
        val other = CompletableFuture.supplyAsync { answerView }
        check(other.get(5, TimeUnit.SECONDS) === empty)
        decisions += CompletableFuture.supplyAsync { Hub.relyingOnMap }
        decisions += CompletableFuture.supplyAsync { Hub.approximate }
        for (d in decisions)
            check(runCatching { d.get(50, TimeUnit.MILLISECONDS) }.exceptionOrNull() is TimeoutException)
    }
    linkRead()
    for (d in decisions) check(!d.get(5, TimeUnit.SECONDS))
    val published = answerView
    withAnswer { fits.keepPlaces(places.toList(), 4.0) }
    check(answerView === published)
    fun clearEarly() {
        withAnswer {
            fits.clear()
            return
        }
    }
    clearEarly()
    check(answerView == empty)
}
