// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ActiveEngineTest {

    @Test fun lastImportedReadyModelStaysActive() {
        assertEquals("parakeet", ModelManager.resolveActiveEngine("parakeet", whisperReady = true, parakeetReady = true))
        assertEquals("whisper", ModelManager.resolveActiveEngine("whisper", whisperReady = true, parakeetReady = true))
    }

    @Test fun missingPreferredFallsBackToTheOtherReadyModel() {
        assertEquals("whisper", ModelManager.resolveActiveEngine("parakeet", whisperReady = true, parakeetReady = false))
        assertEquals("parakeet", ModelManager.resolveActiveEngine("whisper", whisperReady = false, parakeetReady = true))
    }

    @Test fun noPreferenceDefaultsToWhisperThenParakeet() {
        assertEquals("whisper", ModelManager.resolveActiveEngine(null, whisperReady = true, parakeetReady = true))
        assertEquals("parakeet", ModelManager.resolveActiveEngine(null, whisperReady = false, parakeetReady = true))
    }

    @Test fun nothingReadyKeepsThePreferenceForReporting() {
        assertEquals("parakeet", ModelManager.resolveActiveEngine("parakeet", whisperReady = false, parakeetReady = false))
        assertEquals("whisper", ModelManager.resolveActiveEngine(null, whisperReady = false, parakeetReady = false))
    }
}
