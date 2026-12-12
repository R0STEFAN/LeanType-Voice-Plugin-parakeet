// SPDX-License-Identifier: GPL-3.0-only
package com.leanbitlab.leantype.voice.offline.security

import com.leanbitlab.leantype.voice.offline.model.ModelManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineTypeTest {
    @Test fun onlyWhisperAndParakeetNameAModelFile() {
        assertTrue(ModelManager.isKnownEngine("whisper"))
        assertTrue(ModelManager.isKnownEngine("parakeet"))
        for (name in listOf("", ".", "..", "../..", "whisper/..", "parakeet/..", "vosk")) {
            assertFalse(name, ModelManager.isKnownEngine(name))
        }
    }
}
