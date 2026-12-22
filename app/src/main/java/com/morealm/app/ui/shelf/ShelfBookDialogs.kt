package com.morealm.app.ui.shelf

import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.morealm.app.domain.cover.CoverCatalog
import com.morealm.app.domain.cover.CoverChoice
import com.morealm.app.domain.entity.Book
import com.morealm.app.presentation.shelf.ShelfBookActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun BookMenuItem(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
internal fun LocalBookDetails(book: Book, actions: ShelfBookActions, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by rememberSaveable(book.id) { mutableStateOf(book.title) }
    var author by rememberSaveable(book.id) { mutableStateOf(book.author) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val details by produceState(book.fileSize to book.fileMtime, book.id, book.localPath) {
        value = actions.fileDetails(book)
    }
    val date = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    fun time(value: Long) = if (value > 0L) date.format(Date(value)) else "未知"
    AlertDialog(
        onDismissRequest = { if (!saving) dismiss() },
        title = { Text("书籍详情") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(title, { title = it; error = false }, Modifier.fillMaxWidth(),
                    enabled = !saving, singleLine = true, label = { Text("书名") }, isError = title.isBlank())
                OutlinedTextField(author, { author = it; error = false }, Modifier.fillMaxWidth(),
                    enabled = !saving, singleLine = true, label = { Text("作者") })
                if (error) Text("未保存，请确认书籍仍在书架中", color = MaterialTheme.colorScheme.error)
                val size = if (details.first > 0) Formatter.formatFileSize(context, details.first) else "未知"
                Text("格式　${book.format.name}　·　$size")
                Text("修改　${time(details.second)}")
                Text("导入　${time(book.addedAt)}")
                val path = book.localPath.orEmpty()
                SelectionContainer {
                    Text(if (path.startsWith("file://")) Uri.parse(path).path ?: path else path,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("只修改书架信息，原文件不变。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = title.isNotBlank() && !saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        if (actions.saveDetails(book.id, title, author)) dismiss() else error = true
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = true }
                    finally { saving = false }
                }
            }) { Text(if (saving) "保存中…" else "保存") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = dismiss) { Text("关闭") } },
    )
}

@Composable
internal fun OnlineCoverPicker(book: Book, actions: ShelfBookActions, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var query by rememberSaveable(book.id) { mutableStateOf(book.title) }
    var catalog by rememberSaveable { mutableStateOf(CoverCatalog.APPLE) }
    var request by remember { mutableStateOf<Job?>(null) }
    var results by remember { mutableStateOf<List<CoverChoice>>(emptyList()) }
    var selected by remember { mutableStateOf<CoverChoice?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    fun reset() {
        request?.cancel()
        request = null
        results = emptyList()
        selected = null
        message = null
    }
    fun search() {
        if (query.isBlank() || saving) return
        focus.clearFocus()
        reset()
        request = scope.launch {
            try {
                results = actions.search(catalog, query)
                selected = results.firstOrNull()
                if (results.isEmpty()) message = "没找到封面，试试其他关键词或书目源。"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "无法获取封面，请检查网络或切换书目源。" }
            finally { if (request === coroutineContext[Job]) request = null }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) dismiss() },
        title = { Text("下载书籍封面") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(query, { reset(); query = it }, Modifier.weight(1f), enabled = !saving,
                        label = { Text("书名或作者") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { search() }))
                    TextButton(enabled = !saving && query.isNotBlank() && request == null, onClick = { search() }) { Text("搜索") }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CoverCatalog.entries.forEach { source ->
                        FilterChip(selected = source == catalog, onClick = {
                            if (catalog != source) { reset(); catalog = source }
                        }, enabled = !saving, label = { Text(source.label) })
                    }
                }
                if (request != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                selected?.let { choice ->
                    AsyncImage(model = choice.url, contentDescription = "封面预览", contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth().height(235.dp),
                        onError = { if (choice == selected && !saving) message = "无法预览，请换一张或检查网络。" })
                    Text(listOf(choice.title, choice.author).filter(String::isNotBlank).joinToString(" · "),
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(results, key = { it.url }) { item ->
                            val outline = if (item == choice) Modifier.border(2.dp, MaterialTheme.colorScheme.primary) else Modifier
                            AsyncImage(item.url, item.title, Modifier.size(54.dp, 76.dp).then(outline)
                                .clickable(enabled = !saving) { message = null; selected = item }.padding(3.dp),
                                contentScale = ContentScale.Fit)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected != null && !saving, onClick = {
                val choice = selected ?: return@TextButton
                saving = true
                scope.launch {
                    try { actions.download(book, choice); dismiss() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { message = "下载失败，原封面已保留。请重试。" }
                    finally { saving = false }
                }
            }) { Text(if (saving) "下载中…" else "使用封面") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = dismiss) { Text("取消") } },
    )
}
