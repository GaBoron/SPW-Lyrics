package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.domain.CandidateScore

/** Applies the uniform hard recording gate without source-specific threshold relaxation. */
internal object PreferredSourceMatchPolicy {
    fun accepts(candidate: CandidateScore): Boolean = candidate.passesAutomaticGate
}
