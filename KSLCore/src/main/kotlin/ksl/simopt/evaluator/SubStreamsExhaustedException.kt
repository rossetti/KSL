package ksl.simopt.evaluator

/**
 * Thrown by a [StreamTapePolicy] that cannot place the runs of a request: the tape has no room
 * left for them. It is thrown before any run of the request starts.
 *
 * A solver whose evaluation throws it does not fail: it takes no further iteration, keeps the
 * best solution it has found, and records "No Sub-Streams Left" as the reason its run ended.
 * The refused request is not counted as evaluated or requested. A solver member of a
 * concurrent run therefore completes rather than fails. A benchmark problem whose confirmation
 * or verification is refused is recorded without it.
 *
 * @param message what could not be placed, and why
 */
class SubStreamsExhaustedException(message: String) : IllegalStateException(message)
