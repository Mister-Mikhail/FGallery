package com.mistermikhail.fgallery

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.mistermikhail.fgallery.data.MediaItem
import com.mistermikhail.fgallery.data.MediaKind
import com.mistermikhail.fgallery.ui.LocalViewerTiles
import com.mistermikhail.fgallery.ui.MosaicGrid
import com.mistermikhail.fgallery.ui.ViewerTiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class GalleryMosaicTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun folderWithOnePortraitShowsAFittedTileAndOpensTheFile() {
        val item = MediaItem(
            id = 1L,
            uri = Uri.parse("content://gallery-test/portrait.jpg"),
            name = "portrait.jpg",
            mimeType = "image/jpeg",
            kind = MediaKind.IMAGE,
            dateTakenMillis = 0L,
            width = 300,
            height = 1200,
            durationMillis = 0L,
            album = "Portrait",
            relativePath = "Pictures/Portrait/",
            sizeBytes = 1L,
        )
        val tiles = ViewerTiles()
        var opened: MediaItem? = null
        rule.setContent {
            CompositionLocalProvider(LocalViewerTiles provides tiles) {
                MosaicGrid(
                    rows = listOf(listOf(item)),
                    state = rememberLazyListState(),
                    modifier = Modifier.fillMaxSize(),
                    onOpenMedia = { opened = it },
                    cleanupMode = false,
                    selectedIds = emptySet(),
                    onToggleSelection = {},
                    onLongPressSelection = {},
                    activeLiveVideoId = null,
                )
            }
        }
        rule.onNodeWithContentDescription(item.name).assertIsDisplayed().performClick()
        rule.runOnIdle {
            val tile = checkNotNull(tiles.visible[item.uriKey])
            val screen = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics
            val tileSize = tile.coordinates.size
            assertTrue("A one-file folder must keep a tiled preview", tileSize.width < screen.widthPixels)
            assertEquals(tileSize.width, tileSize.height)
            assertEquals(with(rule.density) { 156.dp.roundToPx() }, tileSize.width)
            assertTrue("The portrait must fit including its top and bottom", tile.fit)
            assertEquals(item, opened)
        }
    }
}
