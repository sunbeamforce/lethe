// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.junit

import org.junit.jupiter.api.extension.ExtendWith

/** Gives the test class its own Lethe database (see [LetheExtension]). */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@ExtendWith(LetheExtension::class)
public annotation class LetheTest
