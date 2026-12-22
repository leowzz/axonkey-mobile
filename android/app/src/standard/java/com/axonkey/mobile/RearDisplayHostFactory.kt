package com.axonkey.mobile

import androidx.activity.ComponentActivity

internal fun createRearDisplayHostAdapter(
    activity: ComponentActivity,
    callbacks: RearDisplayHostCallbacks,
): RearDisplayHostAdapter = NoOpRearDisplayHostAdapter()

private class NoOpRearDisplayHostAdapter : RearDisplayHostAdapter
