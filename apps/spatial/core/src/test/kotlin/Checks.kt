package io.github.haor.overlap.core

internal inline fun check(name: String, ok: Boolean, detail: () -> String = { "" }) {
    check(ok) { "$name ${detail()}".trimEnd() }
}

private val checks =
    listOf(
        ::cameraTimingChecks,
        ::squareCamera,
        ::selfCalibration,
        ::networkChecks,
        ::networksInRecovery,
        ::wallsBeforeBuild,
    ) +
        keepChecks +
        listOf(
            ::updateChecks,
            ::circuits,
            ::roomChecks,
            ::accuracyChecks,
            ::recallChecks,
            ::anchorFrames,
            ::anchorBaseline,
            ::anchorStop,
            ::surroundings,
            ::askedLook,
            ::secondMeasurement,
            ::verticalGlance,
            ::cameras,
            ::pauses,
            ::halfTurns,
            ::joinedRooms,
            ::joinedAfterMove,
            ::joinedInMotion,
            ::joinedAtStation,
            ::joinedWithOffset,
            ::joinedInPause,
            ::movedStation,
            ::pairInclination,
            ::openings,
            ::heldLook,
            ::heldLookAsleep,
            ::heldLookFaults,
            ::heldLookEnds,
            ::afterReturn,
            ::afterRoomReturn,
            ::finderPace,
            ::networkUnits,
            ::networksAfterWake,
            ::returnLog,
            ::directions,
            ::readingTime,
            ::smallThing,
            ::weakDetections,
            ::steadyPictures,
            ::briefGlimpse,
            ::calmSearch,
            ::aimRing,
            ::eyeIntent,
            ::readingTheCard,
            ::removePlaces,
            ::turning,
            ::hiddenStation,
            ::sameDirection,
            ::stereoShift,
            ::tiltedSweep,
            ::measuredTriangle,
            ::staleStation,
            ::conflictingList,
            ::correctedList,
            ::lateSweep,
            ::lateJudgement,
            ::confirmedViews,
            ::inclinedTriangle,
            ::otherHousing,
            ::leaningHousing,
            ::turningViews,
            ::croppedViews,
            ::onePlaceEach,
            ::wrongDistance,
            ::wrongSize,
            ::twoInOnePicture,
            ::independentUpdates,
            ::sweepViews,
            ::guidedSweeps,
            ::eitherSide,
            ::busySolver,
            ::completedSweep,
            ::stalledVisit,
            ::betterPlace,
            ::roughLooks,
            ::uncertainTurn,
            ::gravityAboutPair,
            ::measuredSlope,
            ::narrowPair,
            ::manyOrders,
            ::reflectedPair,
            ::changedList,
            ::optionalStations,
            ::fifthTarget,
            ::otherTarget,
            ::equalTurns,
            ::completedStep,
            ::visits,
            ::lost,
        )

/** Run one check with :core:checks -x :core:orderChecks --args="narrowPair". */
fun main(args: Array<String>) {
    val names = args.filterNot { it == "--times" }.toSet()
    val all = checks.map { it.name }
    require(all.distinct().size == all.size) { "Duplicate check name" }
    if (names == setOf("--list")) {
        all.forEach(::println)
        return
    }
    val unknown = names - all.toSet()
    require(unknown.isEmpty()) { "Unknown checks $unknown. Use --list for names." }
    for (test in checks) {
        if (names.isNotEmpty() && test.name !in names) continue
        val start = System.nanoTime()
        try {
            test()
        } catch (failure: Throwable) {
            System.err.println("FAILED ${test.name}")
            throw failure
        }
        if ("--times" in args)
            System.err.println("${test.name} ${(System.nanoTime() - start) / 1e6} ms")
    }
    println("ok")
}
