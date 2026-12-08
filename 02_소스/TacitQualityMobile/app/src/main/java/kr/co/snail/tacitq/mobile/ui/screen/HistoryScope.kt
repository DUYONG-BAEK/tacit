package kr.co.snail.tacitq.mobile.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.co.snail.tacitq.mobile.ai.AiClasses
import kr.co.snail.tacitq.mobile.ai.AiMessages
import kr.co.snail.tacitq.mobile.ai.AiResultsApi
import kr.co.snail.tacitq.mobile.ui.theme.T
import java.time.LocalDate

/**
 * 이력(M-05)·통계(M-08) 공통 조회 조건 줄(2026-12-08) — 기간 · 날짜 지정 · 2시간 단위 시각 · 스테이션 · 면.
 * 조건은 [HistoryCond] 하나로 두 탭이 같이 쓴다(한쪽에서 바꾸면 다른 쪽도 같은 조건).
 */
@Composable
internal fun ScopePicker(cond: HistoryCond, stationId: String, faces: List<String>, onChange: (HistoryCond) -> Unit) {
    val day = parseDay(cond.dayText)
    Chips(Period.entries.map { it to it.label }, cond.period) { onChange(cond.copy(period = it)) }
    if (cond.period == Period.DAY) OutlinedTextField(
        value = cond.dayText, onValueChange = { onChange(cond.copy(dayText = it)) },
        label = { Text("날짜 (예: ${LocalDate.now()})") }, singleLine = true, isError = day == null,
        supportingText = { if (day == null) Text("2026-12-08 또는 20261208 형식으로 넣으세요") },
        modifier = Modifier.fillMaxWidth(),
    )
    // 시각 — 하루짜리 기간(오늘·어제·날짜 지정)만. 고르지 않으면 하루 전체
    if (cond.period.singleDay)
        Chips(listOf<Pair<Int?, String>>(null to "하루 전체") + SLOTS.map { it to slotLabel(it) }, cond.slot) { onChange(cond.copy(slot = it)) }
    Chips(listOf(false to "이 스테이션 (${stationId.ifBlank { "미설정" }})", true to "전체 스테이션"), cond.allStations) {
        onChange(cond.copy(allStations = it))
    }
    Chips(listOf<Pair<String?, String>>(null to "전체 면") + faces.map { it to it }, cond.face) { onChange(cond.copy(face = it)) }
}

/** 결함 종류 고르기 — 종류가 많아(모델 18종) 칩 대신 펼침 목록. [defects] 가 비면(서버 조회 실패) 지금 값만 */
@Composable
internal fun DefectPicker(defects: List<String>, value: String?, onPick: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val options = listOf<String?>(null) + defects + listOfNotNull(value?.takeIf { it !in defects })
    Box {
        Text(
            "결함 종류: ${value ?: "전체"} ▾", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (value != null) T.Purple else T.Muted,
            modifier = Modifier.clickable { open = true }.padding(top = 6.dp, bottom = 6.dp, end = 14.dp),
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { d -> DropdownMenuItem(text = { Text(d ?: "전체") }, onClick = { open = false; onPick(d) }) }
        }
    }
}

/** 서버 모델의 면·결함 종류 이름(`GET /classes`) — 화면에 들어올 때 한 번 받는다. 실패하면 null(면은 기본 순서, 결함 고르기는 비움) */
@Composable
internal fun rememberClasses(api: AiResultsApi): AiClasses? {
    var classes by remember { mutableStateOf<AiClasses?>(null) }
    LaunchedEffect(api) {
        classes = withContext(Dispatchers.IO) {
            runCatching { api.classes().takeIf { it.code == 200 }?.let { AiMessages.parseClasses(it.body) } }.getOrNull()
        }
    }
    return classes
}

/** 하나만 고르는 글자 칩 줄 — ● 고른 것 · ○ 나머지. 폭이 모자라면 다음 줄로 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <V> Chips(options: List<Pair<V, String>>, value: V, modifier: Modifier = Modifier, onPick: (V) -> Unit) {
    FlowRow(modifier.padding(vertical = 2.dp)) {
        options.forEach { (v, label) ->
            val on = v == value
            Text(
                (if (on) "● " else "○ ") + label, fontSize = 13.sp, color = if (on) T.Purple else T.Muted,
                modifier = Modifier.clickable { onPick(v) }.padding(end = 14.dp, top = 4.dp, bottom = 4.dp),
            )
        }
    }
}
