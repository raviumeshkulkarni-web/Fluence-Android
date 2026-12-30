package com.groq.voicetyper.offline.tinyasr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TinyAsrTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsePiecesJson_joinsWordsAndPunctuation() {
        val raw = """[[{"text":"Hello","start":0.1,"end":0.3},{"text":",","join":true,"start":0.3,"end":0.35},{"text":"world.","start":0.4,"end":0.7}],[{"text":"Second","start":1.0,"end":1.2},{"text":"line.","start":1.2,"end":1.5}]]"""
        assertEquals("Hello, world. Second line.", parseTinyAsrPiecesJson(raw))
    }

    @Test
    fun parsePiecesJson_handlesEmptyInput() {
        assertEquals("", parseTinyAsrPiecesJson(""))
        assertEquals("", parseTinyAsrPiecesJson("[]"))
    }

    @Test
    fun verifiedMarker_validatesSizesAndSha() {
        val dir = tempFolder.newFolder("tinyasr")
        val model = File(dir, TinyAsrModelManager.MODEL_FILENAME).apply { writeBytes(ByteArray(128)) }
        val vad = File(dir, TinyAsrModelManager.VAD_FILENAME).apply { writeBytes(ByteArray(64)) }

        assertFalse(TinyAsrModelManager.isVerifiedByMarker(dir))

        TinyAsrModelManager.writeVerifiedMarker(
            dir,
            TinyAsrModelManager.expectedArchiveSha256,
            TinyAsrModelManager.expectedVadArchiveSha256,
            model.length(),
            vad.length()
        )
        assertTrue(TinyAsrModelManager.isVerifiedByMarker(dir))

        // Mutating model size must invalidate the marker.
        model.writeBytes(ByteArray(129))
        assertFalse(TinyAsrModelManager.isVerifiedByMarker(dir))
    }

    @Test
    fun verifiedMarker_rejectsWrongSha() {
        val dir = tempFolder.newFolder("tinyasr_bad_sha")
        val model = File(dir, TinyAsrModelManager.MODEL_FILENAME).apply { writeBytes(ByteArray(128)) }
        val vad = File(dir, TinyAsrModelManager.VAD_FILENAME).apply { writeBytes(ByteArray(64)) }

        TinyAsrModelManager.writeVerifiedMarker(
            dir,
            "0".repeat(64),
            TinyAsrModelManager.expectedVadArchiveSha256,
            model.length(),
            vad.length()
        )
        assertFalse(TinyAsrModelManager.isVerifiedByMarker(dir))

        TinyAsrModelManager.writeVerifiedMarker(
            dir,
            TinyAsrModelManager.expectedArchiveSha256,
            "0".repeat(64),
            model.length(),
            vad.length()
        )
        assertFalse(TinyAsrModelManager.isVerifiedByMarker(dir))
    }
}
