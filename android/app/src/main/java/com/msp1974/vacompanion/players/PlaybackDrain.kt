package com.msp1974.vacompanion.players

/** Works out how long a stopped AudioTrack needs to play the audio still in its buffer. */
object PlaybackDrain {
    /** Covers the mixer picking up the last frames. */
    const val MARGIN_MS = 100L

    /**
     * [headPosition] is AudioTrack.getPlaybackHeadPosition(), an unsigned 32 bit count. Blocking
     * writes leave no more than [bufferFrames] unplayed, so that caps the wait on devices whose
     * audio driver reports the position wrongly.
     */
    fun waitMs(framesWritten: Long, headPosition: Int, bufferFrames: Int, sampleRate: Int): Long {
        if (framesWritten <= 0 || sampleRate <= 0) return 0
        val played = headPosition.toLong() and 0xFFFFFFFFL
        val remaining = (framesWritten - played).coerceIn(0L, bufferFrames.coerceAtLeast(0).toLong())
        return (remaining * 1000 + sampleRate - 1) / sampleRate + MARGIN_MS
    }
}
