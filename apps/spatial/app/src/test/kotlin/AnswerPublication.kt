package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** A link callback sees the live fit. Other threads still see the last complete operation. */
internal fun answerPublication() {
    val places = listOf(Station("a", 2, Move.NONE, 8), Station("b", 2, Move.NONE, 9))
    val fit = Found("home", places, list = places, at = 5.0)
    val empty = answerView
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
        val other = CompletableFuture.supplyAsync { answerView }
        check(other.get(5, TimeUnit.SECONDS) === empty)
    }
    linkRead()
    val published = answerView
    withAnswer { fits.keepPlaces(places.toList(), 4.0) }
    check(answerView === published)
    withAnswer { fits.clear() }
    check(answerView == empty)
}
