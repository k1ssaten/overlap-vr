package io.github.haor.overlap.core

internal fun pcReplies() {
    // The worker ran just before expiry. The next read cannot wait for another worker tick.
    val correction =
        PCReply("aligned", .008, stationError = .0041, handError = .0092)
            .corrected(100.015)
            .corrected(100.5)
    check(correction.at(100.514).word == "aligned")
    check(correction.at(100.514).handError == .0092)
    check(correction.at(100.515).word.isEmpty())
    check(correction.at(100.515).handError == null && correction.at(100.515).stationError == null)
    check(correction.at(101.0).word.isEmpty() && correction.at(101.0).near == .0)
    check(PCReply("relook").corrected(100.0).at(101.0).word == "relook")

    // The guide itself makes the PC say "looking". That must not hide a complaint from before.
    check(fitsPC("aligned") == true && fitsPC("rough") == false && fitsPC("moved") == false)
    check(listOf("looking", "no_head", "asleep", "joining", "").all { fitsPC(it) == null })
}
