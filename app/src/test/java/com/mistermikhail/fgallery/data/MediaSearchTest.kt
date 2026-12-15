package com.mistermikhail.fgallery.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSearchTest {
    @Test fun stlQueryMatchesExtensionsAndKnownMimeTypes() {
        for (term in listOf("stl", ".STL", "*.stl", "  STL  ")) {
            val search = MediaSearch.from(term)
            assertTrue(search.isFileType)
            assertTrue(search.matches("Bracket.STL", "application/octet-stream"))
            assertTrue(search.matches("Part", "application/sla"))
            assertFalse(search.matches("Instructions for STL.pdf", "application/pdf"))
            assertFalse(search.matches("Part.glb", "model/stl"))
        }
    }

    @Test fun discoveredFileTypesAndOrdinaryNamesHaveDistinctMatching() {
        val byType = MediaSearch.from("PDF") { it == "pdf" }
        assertTrue(byType.isFileType)
        assertTrue(byType.matches("Receipt.pdf", "application/pdf"))
        assertFalse(byType.matches("pdf-preview.jpg", "image/jpeg"))
        val byName = MediaSearch.from(" front gear ")
        assertFalse(byName.isFileType)
        assertTrue(byName.matches("Front Gear.stl", "model/stl"))
    }
}
