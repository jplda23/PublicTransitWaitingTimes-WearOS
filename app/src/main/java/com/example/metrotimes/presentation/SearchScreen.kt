package com.example.metrotimes.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text

private const val MAX_RESULTS = 30

/**
 * Lets the user search all bundled stations (not just the nearest ones) and
 * mark/unmark favorites. Text entry is an inline field that grabs focus as
 * soon as the screen opens, which brings up the watch's own default input
 * method directly (keyboard, on this device) - deliberately not a voice-first
 * picker intent, since that's slower for short station names.
 */
@Composable
fun SearchScreen(
    stopRepository: CombinedStopRepository,
    cityId: String?,
    favoriteIds: Set<String>,
    onToggleFavorite: (String) -> Unit
) {
    var allStops by remember { mutableStateOf<List<Stop>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(cityId) {
        // cityId is only null for the brief window before the first GPS fix -
        // if it's already known by the time this screen opens, re-running on
        // a (rare) later change is harmless since allStops() is itself cached.
        allStops = cityId?.let { stopRepository.allStops(it) } ?: emptyList()
        focusRequester.requestFocus()
        keyboardController?.show()
    }

    val results = remember(query, allStops) {
        if (query.isBlank()) {
            emptyList()
        } else {
            allStops.filter { it.name.contains(query, ignoreCase = true) }.take(MAX_RESULTS)
        }
    }

    val listState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(contentPadding = contentPadding, state = listState) {
            item {
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = MaterialTheme.typography.bodyLarge.fontSize
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .background(MaterialTheme.colorScheme.surfaceContainer, RectangleShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
            if (query.isNotBlank() && results.isEmpty()) {
                item { Text("No matching stations") }
            }
            items(results) { stop ->
                val star = if (stop.uniqueId in favoriteIds) "★" else "☆"
                OutlinedButton(
                    onClick = { onToggleFavorite(stop.uniqueId) },
                    modifier = Modifier.padding(vertical = 2.dp)
                ) {
                    Text("$star ${stop.name}")
                }
            }
        }
    }
}
