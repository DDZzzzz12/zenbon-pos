package org.example.project.ecr.db

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** The host clock in the host's zone: [ProductCategoryRepositoryImpl]'s default when no clock is injected. */
@OptIn(ExperimentalTime::class)
internal fun systemNow(): LocalDateTime = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
