// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceInputStatusTest {
  private val speechDogOnly =
    ExternalSpeechState(
      speechDogInstalled = true,
      speechDogIsDefaultOrOnly = true,
      hasAnyExternalApp = true,
      defaultAppLabel = "SpeechDog",
      multipleNoDefault = false,
    )
  private val multipleNoDefault =
    ExternalSpeechState(
      speechDogInstalled = true,
      speechDogIsDefaultOrOnly = false,
      hasAnyExternalApp = true,
      defaultAppLabel = null,
      multipleNoDefault = true,
    )
  private val noExternal =
    ExternalSpeechState(
      speechDogInstalled = false,
      speechDogIsDefaultOrOnly = false,
      hasAnyExternalApp = false,
      defaultAppLabel = null,
      multipleNoDefault = false,
    )

  @Test fun builtInAndExternalCombinesBoth() {
    assertEquals(
      VoiceEngineStatus.BuiltInAndExternal("German, French", "SpeechDog", multipleNoDefault = false),
      resolveVoiceEngineStatus(preferExternal = false, listOf("German", "French"), speechDogOnly),
    )
  }

  @Test fun builtInOnlySummarizesMoreThanThreeLanguages() {
    assertEquals(
      VoiceEngineStatus.BuiltInOnly("German, French +2"),
      resolveVoiceEngineStatus(preferExternal = false, listOf("German", "French", "Spanish", "Italian"), noExternal),
    )
  }

  @Test fun preferExternalIgnoresInstalledBuiltInModels() {
    assertEquals(
      VoiceEngineStatus.ExternalOnly("SpeechDog", multipleNoDefault = false),
      resolveVoiceEngineStatus(preferExternal = true, listOf("German"), speechDogOnly),
    )
    assertEquals(
      VoiceEngineStatus.NoSpeechApp,
      resolveVoiceEngineStatus(preferExternal = true, listOf("German"), noExternal),
    )
  }

  @Test fun multipleAppsWithNoDefaultReportedClearly() {
    assertEquals(
      VoiceEngineStatus.ExternalOnly(null, multipleNoDefault = true),
      resolveVoiceEngineStatus(preferExternal = false, emptyList(), multipleNoDefault),
    )
  }

  @Test fun nothingInstalledReportsNotSetUp() {
    assertEquals(
      VoiceEngineStatus.NotSetUp,
      resolveVoiceEngineStatus(preferExternal = false, emptyList(), noExternal),
    )
  }
}
