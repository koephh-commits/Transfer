// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * The multi-select look and behaviour of the library (LibraryScreen.kt), shared by the three pickers of the send
 * screen: photos, videos and files. The rules are the same everywhere:
 *   - a long press on an item starts the ticking mode with that item ticked;
 *   - in the mode a tap ticks / unticks, and a long press on another item ticks the whole range up to it;
 *   - the top bar shows a cross (ends the mode), the number ticked and "الكل" / "إلغاء الكل";
 *   - Back ends the mode first.
 * One difference from the library, on purpose: what is ticked here is the list to send, shared by all the pickers,
 * so ending the mode keeps the ticks (the library's cross clears them, because there they only feed one action).
 * The ticking logic itself is core/MultiSelection.kt.
 */

/** An extra entry for the "⋮" menu of [PickerToolbar]. */
internal class PickerMenuAction(val label: String, val onClick: () -> Unit)

/** The tint of a ticked row, the same as in the library. */
@Composable
internal fun pickedTint(): Color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)

/**
 * The top bar of a picker. Outside the mode: back, [title] and the menu. In the mode: the cross, the number ticked
 * ([pickedCount], of everything on the send screen) and "الكل" for what is on screen ([canSelectAll] hides it when
 * there is nothing to tick, for example inside a folder that is already ticked). [canSelect] false hides the menu
 * that starts the mode (nothing on screen can be ticked yet: no permission, still loading, empty).
 */
@Composable
internal fun PickerToolbar(
    title: String,
    selecting: Boolean,
    pickedCount: Int,
    canSelectAll: Boolean,
    allSelected: Boolean,
    canSelect: Boolean,
    onBack: () -> Unit,
    onExitSelecting: () -> Unit,
    onStartSelecting: () -> Unit,
    onToggleAll: () -> Unit,
    extraAction: PickerMenuAction? = null,
    /** false for a picker that lives inside a tab of the send screen, at its top level: nothing to go back to. */
    showBack: Boolean = true
) {
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (selecting) {
            ToolbarButton(tr("إنهاء التحديد", "Finish selection"), onClick = onExitSelecting) {
                Icon(Icons.Default.Close, contentDescription = tr("إنهاء التحديد", "Finish selection"), modifier = Modifier.size(22.dp))
            }
        } else if (showBack) {
            ToolbarButton(tr("رجوع", "Back"), onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("رجوع", "Back"), modifier = Modifier.size(24.dp))
            }
        }
        Column(Modifier.weight(1f).padding(start = if (!selecting && !showBack) 12.dp else 4.dp, end = 4.dp)) {
            Text(
                if (!selecting) title else if (pickedCount == 0) tr("اختر عناصر", "Select items") else tr("$pickedCount محدد", "$pickedCount selected"),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (selecting) {
                Text(
                    tr("اضغط مطولًا لتحديد نطاق", "Long-press to select a range"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (selecting && canSelectAll) {
            TextButton(onClick = onToggleAll) { Text(if (allSelected) tr("إلغاء الكل", "Deselect all") else tr("الكل", "All")) }
        }
        if (canSelect) {
            Box {
                ToolbarButton(tr("المزيد", "More"), onClick = { menu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = tr("المزيد", "More"), modifier = Modifier.size(24.dp))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (selecting) tr("إنهاء التحديد", "Finish selection") else tr("تحديد متعدد", "Multi-select")) },
                        onClick = {
                            menu = false
                            if (selecting) onExitSelecting() else onStartSelecting()
                        }
                    )
                    if (extraAction != null) {
                        DropdownMenuItem(
                            text = { Text(extraAction.label) },
                            onClick = {
                                menu = false
                                extraAction.onClick()
                            }
                        )
                    }
                }
            }
        }
    }
}
