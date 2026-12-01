package com.njlabs.showjava.jobs

internal enum class JobStage { STARTING, DECOMPILING, SAVING }

internal enum class JobFailure { LOW_STORAGE, INPUT_UNREADABLE, ENGINE, OUTPUT }
