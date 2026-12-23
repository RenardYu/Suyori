package dev.mobileagent

import android.app.Activity
import android.os.Build
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun SearchMenu(store: Workspace, prompt: ToolPrompt, action: DeviceAction.Search) {
    val context = LocalContext.current
    val sender = prompt.system
    if (sender != null) {
        val system = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            prompt.answer.complete(it.resultCode == Activity.RESULT_OK)
        }
        LaunchedEffect(prompt) {
            if (!prompt.launched) {
                prompt.launched = true
                try { system.launch(IntentSenderRequest.Builder(sender).build()) }
                catch (_: Exception) { prompt.answer.complete(false) }
            }
        }
        Text("等待系统确认移到回收站…")
        return
    }
    when (val hits = prompt.hits) {
        is SearchHits.Photos -> PhotoResults(prompt, hits)
        null -> {
            val photos = action is DeviceAction.FindPhotos
            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                prompt.permissionDenied = !PhotoCount.available(context)
                prompt.answer.complete(!prompt.permissionDenied)
            }
            fun allow() {
                if (photos && !PhotoCount.available(context)) {
                    if (prompt.launched) return
                    prompt.launched = true
                    try { permission.launch(PhotoCount.permissions) }
                    catch (_: Exception) { prompt.permissionDenied = true; prompt.answer.complete(false) }
                } else prompt.answer.complete(true)
            }
            if (prompt.automatic) {
                LaunchedEffect(prompt) { allow() }
                Text("等待系统授予照片访问权限…")
                return
            }
            Text("允许" + action.label + "？", fontWeight = FontWeight.SemiBold)
            Text("按加入相册的日期 · " + prompt.period?.label, color = quiet, fontSize = 14.sp)
            Text("照片只在本机显示，删除前会再问你。", color = quiet, fontSize = 13.sp)
            Row {
                Button({ allow() }) { Text("允许查找") }
                TextButton({ prompt.answer.complete(false) }) { Text("不查找") }
            }
        }
    }
}

@Composable
private fun PhotoResults(prompt: ToolPrompt, hits: SearchHits.Photos) {
    var selected by remember { mutableStateOf(emptySet<Int>()) }
    val supported = Build.VERSION.SDK_INT >= 30
    Text(hits.period.label + " · " + hits.size + " 张", fontWeight = FontWeight.SemiBold)
    Text("按加入相册时间" + (if (hits.limited) " · 仅获授权的照片" else "") +
        (if (hits.more) " · 最多显示最新 100 张" else ""), fontSize = 13.sp, color = quiet)
    val resolver = LocalContext.current.contentResolver
    LazyVerticalGrid(GridCells.Fixed(4), modifier = Modifier.fillMaxWidth().heightIn(max = 155.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        itemsIndexed(hits.items) { i, item ->
            val thumbnail by produceState<android.graphics.Bitmap?>(null, item.uri) {
                value = withContext(Dispatchers.IO) {
                    runCatching {
                        if (Build.VERSION.SDK_INT >= 29) resolver.loadThumbnail(item.uri, Size(240, 240), null)
                        else {
                            @Suppress("DEPRECATION")
                            android.provider.MediaStore.Images.Thumbnails.getThumbnail(resolver,
                                android.content.ContentUris.parseId(item.uri), android.provider.MediaStore.Images.Thumbnails.MINI_KIND, null)
                        }
                    }.getOrNull()
                }
            }
            Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(8.dp)).background(mist)
                .clickable(enabled = supported) { selected = if (i in selected) selected - i else selected + i }) {
                val bitmap = thumbnail
                if (bitmap != null) Image(bitmap.asImageBitmap(), "照片 " + (i + 1),
                    Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Text(java.time.Instant.ofEpochSecond(item.added).atZone(hits.period.zone).toLocalTime()
                    .toString().take(5), Modifier.align(Alignment.Center), fontSize = 13.sp)
                if (supported) Text(if (i in selected) "✓" else "○", color = Color.White, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.TopEnd).padding(3.dp)
                        .background(if (i in selected) accent else Color.Black.copy(alpha = .4f), RoundedCornerShape(15.dp))
                        .padding(horizontal = 6.dp))
            }
        }
    }
    if (!supported) Text("此系统不支持相册回收站。可选择照片所在文件夹，逐个确认删除。", color = quiet, fontSize = 13.sp)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        if (supported) {
            val all = selected.size == hits.size
            TextButton({ selected = if (all) emptySet() else hits.items.indices.toSet() }) { Text(if (all) "全不选" else "全选") }
            Button({ prompt.choose(selected) }, enabled = selected.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                contentPadding = PaddingValues(horizontal = 12.dp)) { Text("移到回收站 (" + selected.size + ")") }
        }
        TextButton({ prompt.answer.complete(false) }) { Text(if (selected.isEmpty()) "完成" else "不删除") }
    }
}
