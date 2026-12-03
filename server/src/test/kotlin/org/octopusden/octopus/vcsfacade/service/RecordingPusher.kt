package org.octopusden.octopus.vcsfacade.service

/**
 * Stands in for the push: records what it was given, runs [onPush] (a test's way to change what the provider
 * shows), and fails when told to.
 */
class RecordingPusher : ContentPusher {
    val pushes = mutableListOf<Pair<PushTarget, CommitSpec>>()
    var failure: RuntimeException? = null
    var onPush: () -> Unit = {}

    val commits get() = pushes.map { it.second }

    override fun push(
        target: PushTarget,
        commit: CommitSpec,
    ) {
        pushes += target to commit
        onPush()
        failure?.let { throw it }
    }
}
