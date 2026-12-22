package com.morealm.app.ui.shelf

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun ShelfBrowseControls(paged: Boolean, page: Int, pageCount: Int,
    onModeChange: (Boolean) -> Unit, onPageChange: (Int) -> Unit) {
    var jumpOpen by remember { mutableStateOf(false) }
    var input by remember(page) { mutableStateOf((page + 1).toString()) }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { onModeChange(!paged) }) { Text(if (paged) "分页浏览" else "滚动浏览") }
        Spacer(Modifier.weight(1f))
        if (paged) {
            IconButton(onClick = { onPageChange(page - 1) }, enabled = page > 0) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "上一页")
            }
            TextButton(onClick = { input = (page + 1).toString(); jumpOpen = true }) {
                Text("${page + 1} / $pageCount")
            }
            IconButton(onClick = { onPageChange(page + 1) }, enabled = page + 1 < pageCount) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "下一页")
            }
        }
    }
    if (jumpOpen) {
        val target = input.toIntOrNull()
        val valid = target != null && target in 1..pageCount
        AlertDialog(onDismissRequest = { jumpOpen = false }, title = { Text("跳转到指定页") },
            text = {
                OutlinedTextField(value = input, onValueChange = { input = it.filter(Char::isDigit).take(8) },
                    label = { Text("页码（1–$pageCount）") }, singleLine = true,
                    isError = input.isNotEmpty() && !valid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            },
            confirmButton = { TextButton(enabled = valid, onClick = {
                target?.let { onPageChange(it - 1) }; jumpOpen = false
            }) { Text("跳转") } },
            dismissButton = { TextButton(onClick = { jumpOpen = false }) { Text("取消") } })
    }
}
