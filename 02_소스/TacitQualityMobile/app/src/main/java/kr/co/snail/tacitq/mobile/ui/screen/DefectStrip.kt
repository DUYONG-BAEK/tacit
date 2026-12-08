package kr.co.snail.tacitq.mobile.ui.screen

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.co.snail.tacitq.mobile.ai.AiResultsApi
import kr.co.snail.tacitq.mobile.ui.theme.T

/**
 * 면 검사 한 건의 결함 프레임 사진을 가로로 늘어놓는다(2026-12-03, 서버 product_end·이력의 `defect_seqs`, 최대 INSPECT_FRAMES장).
 * 사진마다 서버가 결함 상자·이름을 그려 준다(`/products/{id}/frames/{seq}.jpg?overlay=1`) — 다른 곳의 결함이면 사진마다 다른 상자가 보인다.
 * 누르면 그 장을 원래 크기로 받아 전체 화면(핀치 확대).
 *
 * 화면에 보이는 사진만 받는다 — 이력(M-05)은 한 번에 50건이라 전부 받으면 사진 요청이 수백 개가 된다.
 * 작은 사진은 줄여서 풀고(RGB_565) [ThumbCache] 에 두며, 화면에서 벗어난 사진은 들고 있지 않는다(다시 보이면 캐시에서).
 */
@Composable
fun DefectStrip(productId: String, seqs: List<Long>, api: AiResultsApi, thumbWidth: Dp, modifier: Modifier = Modifier) {
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        seqs.forEach { seq -> DefectThumb(productId, seq, api, thumbWidth) }
    }
}

@Composable
private fun DefectThumb(productId: String, seq: Long, api: AiResultsApi, width: Dp) {
    val targetPx = with(LocalDensity.current) { width.roundToPx() }
    val key = "$productId#$seq"
    var visible by remember(key) { mutableStateOf(false) }
    var image by remember(key) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(key) { mutableStateOf(false) }
    var open by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key, visible) {
        if (!visible) { image = null; return@LaunchedEffect }       // 벗어나면 놓는다 — 캐시에는 남아 있다
        val bmp = ThumbCache.get(key) ?: withContext(Dispatchers.IO) {
            runCatching { api.frameJpeg(productId, seq, overlay = true) }.getOrNull()
                ?.bytes?.let { decodeSmall(it, targetPx) }
        }?.also { ThumbCache.put(key, it) }
        image = bmp?.asImageBitmap()
        failed = bmp == null
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.width(width).aspectRatio(4f / 3f).clip(RoundedCornerShape(6.dp)).background(Color.Black)
                .onGloballyPositioned { c -> visible = c.boundsInWindow().let { it.width > 0f && it.height > 0f } }
                .clickable(enabled = !failed) { open = true },
            contentAlignment = Alignment.Center,
        ) {
            val img = image
            if (img != null) Image(img, contentDescription = "결함 프레임 $seq", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            else Text(if (failed) "사진 없음" else "…", color = Color.White.copy(alpha = 0.75f), fontSize = 11.sp)
        }
        Text("프레임 $seq", fontSize = 10.5.sp, color = T.Muted)
    }
    if (open) FullFrame(productId, seq, api) { open = false }
}

/** 결함 프레임 한 장 전체 화면 — 원래 크기로 따로 받는다 */
@Composable
private fun FullFrame(productId: String, seq: Long, api: AiResultsApi, onDismiss: () -> Unit) {
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var note by remember { mutableStateOf("불러오는 중…") }
    LaunchedEffect(productId, seq) {
        val bmp = withContext(Dispatchers.IO) {
            runCatching { api.frameJpeg(productId, seq, overlay = true) }.getOrNull()
                ?.bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        }
        image = bmp?.asImageBitmap()
        if (bmp == null) note = "사진 없음"
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("프레임 $seq", color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text("닫기", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                     modifier = Modifier.clickable(onClick = onDismiss).padding(8.dp))
            }
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                val img = image
                if (img == null) Text(note, color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp)
                else Zoomable(Modifier.fillMaxSize()) {
                    Image(img, contentDescription = "프레임 $seq", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

/** 작은 사진 — 폭이 [targetPx] 이상인 가장 작은 2의 거듭제곱 배율로 줄여 푼다(1440 폭 → 보통 1/4) */
private fun decodeSmall(bytes: ByteArray, targetPx: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= targetPx) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 })
}

/** 작은 결함 사진 캐시 — 최근 카드·이력이 함께 쓴다. 바이트 기준 [MAX_BYTES] */
private object ThumbCache : LruCache<String, Bitmap>(MAX_BYTES) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

private const val MAX_BYTES = 24 * 1024 * 1024
